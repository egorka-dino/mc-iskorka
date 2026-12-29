"""Долгая память: записи хозяина, выполненные просьбы и разговоры одного мира или сервера.

Один файл на место, в строке одна запись. Файл всегда переписывается целиком через временный, поэтому обрыв оставляет
прежний; строка, которую не прочитать, откладывается рядом и остальным не мешает. Поиск идёт здесь же, без модели.
"""
import contextlib
import fcntl
import json
import logging
import math
import os
import re
import time
from datetime import datetime
from pathlib import Path

from .words import LIKE, SMALL, best, stems

log = logging.getLogger("memory")
FORMAT = 1
MAX_TEXT = 300
NOTES = 200                                    # записи хозяина сами не вытесняются: место кончилось — скажем
KEEP = {"thing": 500, "ask": 300, "talk": 300}  # постройки, прочие просьбы, разговоры: уходят самые старые
SHOW = 8
NEAR = 32                                      # постройка ближе этого к записи — о том же месте
WORLDS = {"minecraft:overworld": "обычный мир", "minecraft:the_nether": "Незер", "minecraft:the_end": "Край"}
COMPASS = ("юг", "юго-запад", "запад", "северо-запад", "север", "северо-восток", "восток", "юго-восток")
SIDES = ("прямо по взгляду хозяина", "впереди справа", "справа от хозяина", "сзади справа", "за спиной хозяина", "сзади слева", "слева от хозяина", "впереди слева")
FOREIGN = "[чужой текст"                       # так игра помечает таблички, книги и имена (Feedback.java)


def clip(text, size=MAX_TEXT):
    """Одна строка без управляющих знаков и кавычек, которыми текст отделён от наших слов."""
    text = re.sub(r"[\s\x00-\x1f\x7f§«»]+", " ", str(text)).strip()
    return text if len(text) <= size else text[:size - 1] + "…"


class Memory:
    """path=None — место, которое не узнать в следующий раз: помним только до выхода."""

    def __init__(self, path=None, title="", clock=time.time):
        self.path, self.title, self.clock = Path(path) if path else None, title, clock
        self.records, self.next, self.seen = [], 1, None
        self.warning = ""      # что сказать хозяину, один раз
        if self.path:
            self._guard(self._load)

    # ---------- файл

    def _guard(self, act):
        """Память не повод ронять мост: если с диском беда, помним до выхода и говорим об этом."""
        try:
            return act()
        except OSError as e:
            log.error("память недоступна: %s", e)
            self._only_now("Память на диске недоступна, поэтому запоминаю только до выхода из мира. Подробности в журнале моста.")

    def _only_now(self, why):
        self.warning, self.path = why, None

    def _signature(self):
        try:
            s = self.path.stat()
            return s.st_ino, s.st_mtime_ns, s.st_size
        except FileNotFoundError:
            return None

    def _load(self):
        self.seen = self._signature()
        self.records = []
        if self.seen is None:
            return
        broken, ids = [], set()
        for raw in self.path.read_bytes().split(b"\n"):
            if not raw.strip():
                continue
            try:
                r = json.loads(raw.decode("utf-8"))
                if isinstance(r, dict) and "iskorka_memory" in r:
                    if r["iskorka_memory"] > FORMAT:
                        self.records = []
                        return self._only_now("Память записана более новой Искоркой. Не трогаю её и запоминаю только до выхода из мира.")
                    self.next = max(self.next, int(r["next"]))
                    continue
                r = _checked(r)
                if r["id"] in ids:
                    raise ValueError("повтор номера")
            except (ValueError, KeyError, TypeError, RecursionError, OverflowError):
                broken.append(raw)
                continue
            ids.add(r["id"])
            self.records.append(r)
        self.next = max([self.next, *(i + 1 for i in ids)])
        if broken:
            with os.fdopen(os.open(self._broken(), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600), "ab") as f:
                f.write(b"\n".join(broken) + b"\n")
                f.flush()
                os.fsync(f.fileno())
            log.error("в памяти не прочитано строк: %s, отложены в %s", len(broken), self._broken().name)
            self.warning = f"Часть памяти испорчена: строк не прочитано {len(broken)}, остальное цело. Испорченное отложено в файл {self._broken().name}."
            self._write()

    def _broken(self):
        return self.path.with_suffix(".broken")

    def _write(self):
        head = {"iskorka_memory": FORMAT, "title": self.title, "next": self.next}
        tmp = self.path.with_suffix(".tmp")
        tmp.unlink(missing_ok=True)
        with os.fdopen(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w", encoding="utf-8") as f:
            f.writelines(json.dumps(r, ensure_ascii=False) + "\n" for r in [head, *self.records])
            f.flush()
            os.fsync(f.fileno())
        tmp.replace(self.path)
        self.seen = self._signature()

    @contextlib.contextmanager
    def _changing(self):
        """Две игры на одном сервере или мост, который ещё закрывается, не должны затирать записи друг друга."""
        folder = None
        try:
            if self.path:
                def lock():
                    nonlocal folder
                    self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
                    folder = os.open(self.path.parent, os.O_RDONLY)
                    fcntl.flock(folder, fcntl.LOCK_EX)
                    if self._signature() != self.seen:
                        self._load()
                self._guard(lock)
            yield
            self._trim()
            if self.path:
                self._guard(self._write)
        finally:
            if folder is not None:
                os.close(folder)

    def _fresh(self):
        if self.path and self._signature() != self.seen:
            self._guard(self._load)

    def _trim(self):
        for kind, most in KEEP.items():
            extra = [r["id"] for r in self.records if _shelf(r) == kind][:-most]
            if extra:
                self.records = [r for r in self.records if r["id"] not in extra]

    def _add(self, **r):
        r = {"id": self.next, "t": round(self.clock()), **r}
        self.next += 1
        self.records.append(r)
        return r

    # ---------- что запоминаем

    def note(self, text, place):
        """Запись по просьбе хозяина. None — место для записей кончилось."""
        text, words = clip(text), set(stems(text))
        with self._changing():
            notes = [r for r in self.records if r["kind"] == "note"]
            same = next((r for r in notes if set(stems(r["text"])) == words and (words or r["text"] == text) and (_near(r, place, 16) if place else "at" not in r)), None)
            if same:
                self.records.remove(same)
            elif len(notes) >= NOTES:
                return None
            return self._add(kind="note", text=text, **_spot(place))

    def ask(self, request, text, answer="", ok=True, did=()):
        """Просьба целиком. Дополняется по ходу дела: сделанное не должно забыться, даже если мост упадёт до ответа."""
        with self._changing():
            r = next((r for r in reversed(self.records) if r.get("request") == request), None) or self._add(kind="ask", request=request, text="", answer="", ok=True, did=[])
            if did and r.get("undone"):  # сама отменила и сделала заново
                r["did"] = []
                del r["undone"]
            r["did"] += did
            r.update(text=clip(text), answer=clip(answer), ok=ok)

    def undone(self, request, whole):
        with self._changing():
            for r in self.records:
                if r.get("request") == request:
                    r["undone"] = "all" if whole else "part"
                    r["answer"] = ""  # «Домик готов!» больше неправда

    def talk(self, user, reply):
        with self._changing():
            self._add(kind="talk", text=clip(user), answer=clip(reply))

    # ---------- вспомнить

    def find(self, query="", oldest=None, newest=None):
        """(записи, точно ли, сколько ещё подходит). oldest и newest — сколько дней назад, считая по календарю."""
        self._fresh()
        today = datetime.fromtimestamp(self.clock()).date()
        days = lambda r: (today - datetime.fromtimestamp(r["t"]).date()).days
        pool = [r for r in self.records if (oldest is None or days(r) <= oldest) and (newest is None or days(r) >= newest)]
        words = stems(query)
        if not words:
            pool.sort(key=lambda r: (r["t"], r["id"]), reverse=True)
            # «Что я просил вчера» по порядку; «что ты помнишь» — сначала записи хозяина.
            chosen = pool if oldest is not None or newest is not None else [r for r in pool if r["kind"] == "note"] + [r for r in pool if r["kind"] != "note"]
            return chosen[:SHOW * 2], True, max(0, len(chosen) - SHOW * 2)
        match = [(r, [best(w, _words(r)) for w in words]) for r in pool]
        rare = [math.log(1 + len(pool) / (1 + sum(q[i] >= SMALL for _, q in match))) for i in range(len(words))]
        exact = any(max(q) >= SMALL for _, q in match)
        rated = []
        for r, q in match:
            score = sum(w * x for w, x in zip(rare, q) if x >= SMALL or not exact and x >= LIKE)
            if score > 0:
                rated.append((score * {"note": 1.5, "thing": 1.2}.get(_shelf(r), 1), r["id"], r))
        rated.sort(key=lambda x: x[:2], reverse=True)
        good = [r for score, _, r in rated if score >= rated[0][0] * 0.3]
        return good[:SHOW], exact, max(0, len(good) - SHOW)

    # ---------- забыть

    def matching(self, query):
        """(о чём речь, точно ли это оно). Записи и постройки — каждая сама по себе, упоминания в прочем — одно целое."""
        self._fresh()
        words = stems(query)
        if not words:
            return [], False
        rated = [(r, [best(w, _words(r)) for w in words]) for r in self.records]
        whole = [r for r, q in rated if min(q) >= SMALL]
        subjects = _subjects(whole)
        if subjects:
            return subjects, True
        if whole:
            return [whole], True
        loose = [r for r, q in rated if max(q) >= LIKE]
        return _subjects(loose) or [[r] for r in loose], False

    def forget(self, ids, query=""):
        """Удаляет записи и всё, где о том же говорится вскользь. Другие записи и постройки остаются."""
        with self._changing():
            gone = [r for r in self.records if r["id"] in ids]
            words = stems(query)
            themes = [t for r in gone if len(t := _words(r, own=True)) >= 2]

            def mentions(r):
                have = _words(r)
                if words and min(best(w, have) for w in words) >= SMALL:
                    return True
                return any(sum(best(w, have) >= SMALL for w in t) >= max(2, len(t) * 0.6) for t in themes)
            more = [r for r in self.records if r not in gone and _shelf(r) in ("ask", "talk") and mentions(r)] if gone else []
            self.records = [r for r in self.records if r not in gone and r not in more]
            return gone

    def forget_all(self):
        with self._changing():
            n, self.records = len(self.records), []
            if self.path:
                self._guard(lambda: self._broken().unlink(missing_ok=True))
        return n

    # ---------- словами для модели

    def tell(self, r, place=None):
        """Одна запись. place — где хозяин сейчас: сторону и расстояние считаем здесь, а не просим модель."""
        head = {"note": "запись по просьбе хозяина", "ask": "просьба хозяина", "talk": "разговор"}[r["kind"]] + ", " + self._when(r["t"]) + ": "
        if r["kind"] == "note":
            return head + f"«{r['text']}»" + (". Место: " + _where(r["at"], r["dim"], place) if "at" in r else "")
        if r["kind"] == "talk":
            return head + f"хозяин сказал «{r['text']}»" + (f", ты ответила «{r['answer']}»" if r["answer"] else "")
        s = head + (f"«{r['text']}»" if r["text"] else "без слов")
        if r.get("undone") == "all":
            return s + ". Потом хозяин это ОТМЕНИЛ: в мире этого больше нет"
        if r["answer"]:
            s += f", ты ответила «{r['answer']}»"
        if r["did"]:
            s += ". Сделано: " + "; ".join(d["what"] + (" — " + _where(d["at"], d["dim"], place) if "at" in d else "") for d in r["did"][-6:])
        elif not r["ok"]:
            s += ". Не вышло"
        return s + (". Потом отменено, но НЕ ВСЁ: часть могла остаться" if r.get("undone") else "")

    def _when(self, t):
        at, today = datetime.fromtimestamp(t), datetime.fromtimestamp(self.clock()).date()
        ago = (today - at.date()).days
        return at.strftime("%d.%m.%Y %H:%M") + (" (сегодня)" if ago == 0 else " (вчера)" if ago == 1 else f" ({ago} дн. назад)" if ago > 1 else "")


# ---------- записи

def _place_ok(r):
    if "at" not in r:
        return
    x, y, z = r["at"]
    if not all(type(c) is int for c in (x, z)) or not (y is None or type(y) is int) or not isinstance(r["dim"], str):
        raise ValueError("место")


def _checked(r):
    """Файл могли поправить руками или испортить: берём только то, что понимаем."""
    if type(r["id"]) is not int or type(r["t"]) not in (int, float) or not isinstance(r["text"], str) or r["kind"] not in ("note", "ask", "talk"):
        raise ValueError("поля")
    datetime.fromtimestamp(r["t"])
    r["text"] = clip(r["text"])
    _place_ok(r)
    if r["kind"] != "note":
        r["answer"] = clip(r["answer"])
    if r["kind"] == "ask":
        if not isinstance(r["request"], str) or type(r["ok"]) is not bool:
            raise ValueError("просьба")
        for d in r["did"]:
            d["what"] = clip(d["what"])
            d["thing"] = bool(d.get("thing"))
            _place_ok(d)
    return r


def _spot(place):
    return {"at": place["at"], "dim": place["dim"]} if place and place.get("at") else {}


def _shelf(r):
    return "thing" if r["kind"] == "ask" and any(d["thing"] for d in r["did"]) and r.get("undone") != "all" else r["kind"]


def _words(r, own=False):
    """own — только слова самого хозяина и названия, без ответа Искорки."""
    return stems(" ".join([r["text"], *(d["what"] for d in r.get("did", ())), "" if own else r.get("answer", "")]))


def _near(a, b, far=NEAR):
    return "at" in a and bool(b.get("at")) and a["dim"] == b["dim"] and math.hypot(a["at"][0] - b["at"][0], a["at"][2] - b["at"][2]) <= far


def _subjects(found):
    """Каждая запись и каждая постройка — отдельный предмет, но постройка у записи о том же месте идёт вместе с ней."""
    notes = [[r] for r in found if r["kind"] == "note"]
    alone = []
    for r in found:
        if _shelf(r) == "thing":
            home = next((n for n in notes if any(_near(d, n[0]) for d in r["did"])), None)
            home.append(r) if home else alone.append([r])
    return notes + alone


def _where(at, dim, place):
    x, y, z = at
    s = f"[{x},{'?' if y is None else y},{z}], {WORLDS.get(dim, dim)}"
    if not place or not place.get("at"):
        return s
    if place["dim"] != dim:
        return s + ", хозяин сейчас в другом измерении"
    dx, dz = x - place["at"][0], z - place["at"][2]
    far = round(math.hypot(dx, dz))
    if far < 16:
        return s + f", совсем рядом с хозяином, {far} блоков"
    to = math.degrees(math.atan2(-dx, dz))  # как yaw в игре: 0 — юг, 90 — запад
    return s + f", {far} блоков, направление {COMPASS[_eighth(to)]} ({SIDES[_eighth(to - place.get('yaw', 0))]})"


def _eighth(degrees):
    return math.floor(degrees / 45 + 0.5) % 8


# ---------- что сделала Искорка

_XYZ = r"\[(-?\d+),(-?\d+|\?),(-?\d+)]"
_CHANGES_BLOCKS = ("place", "fill", "setblock", "clone", "fillbiome")


def _at(m, dim):
    return {"at": [int(m[1]), None if m[2] == "?" else int(m[2]), int(m[3])], "dim": dim}


def deeds(name, args, text, ok, place):
    """Что из ответа инструмента стоит помнить. Место — только из игры: туда она поставила или там стоял хозяин."""
    unsure = not ok and "результат неизвестен" in text
    if not ok and not unsure:
        return []
    here, dim = _spot(place), (place or {}).get("dim", "?")
    line = clip(text.replace("Готово: ", "", 1).split("\n")[0] if FOREIGN not in text else "", 160)
    thing = lambda what, spot=here: {"what": what, "thing": True, **spot}
    if name == "build":
        origin = args.get("origin")
        good = isinstance(origin, list) and len(origin) == 3 and all(isinstance(c, (int, float)) for c in origin)
        out = [thing(f"постройка: {clip(args.get('title') or 'без названия', 80)}", {"at": [math.floor(c) for c in origin], "dim": dim} if good and place else here)]
    elif name == "structure_edit":
        out = [thing({"burn": "сожжено", "remove": "убрано", "replace": "перекрашено"}.get(args.get("action"), "изменено") + ": " + line)]
    elif name == "run_commands":
        out = [d for l in text.split("\n") if (d := _command(l, here, dim))]
        if unsure:
            out = [thing("команды: " + clip("; ".join(map(str, args.get("commands") or [])), 160))]
    elif name in ("rule_write", "rule_enable", "rule_delete"):
        rule = clip(args.get("title") or args.get("name"), 80)
        done = "создано" if name == "rule_write" else "удалено" if name == "rule_delete" else "включено" if args.get("enabled") else "выключено"
        out = [{"what": f"правило мира {done}: {rule}", "thing": name == "rule_write"}]
    elif name in ("summon", "give", "set_world", "effect", "move_player"):
        m = re.search(_XYZ, text) if place else None
        out = [{"what": line or name, "thing": False, **(_at(m, dim) if m else here)}]
    else:
        return []
    return [{**d, "what": d["what"] + " (чем кончилось, неизвестно)"} for d in out] if unsure else out


def _command(line, here, dim):
    command, arrow, answer = line.partition(" → ")
    first = (command.split() or [""])[0].removeprefix("minecraft:")
    if not arrow or answer.startswith("НЕ "):
        return None
    if first == "locate":
        m = re.search(r"найдено: (\S+), координаты " + _XYZ, answer)
        return {"what": f"найдено место {m[1]}", "thing": True, **_at([None, m[2], m[3], m[4]], dim)} if m and here else None
    if first in ("data", "time", "gamerule") and re.search(r"data get| query |^gamerule \S+$", command):
        return None
    changes = any(w in command.split() for w in _CHANGES_BLOCKS)
    m = re.search(r"(?<![\w.~^-])(-?\d+) (-?\d+) (-?\d+)(?![\w.])", command) if changes and here else None
    return {"what": "команда " + clip(command, 100), "thing": changes, **(_at(m, dim) if m else here)}
