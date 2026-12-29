"""Русские слова в разных формах без словаря: «домик», «домика», «дом» должны находить друг друга."""
import re
from functools import lru_cache

_ENDINGS = sorted("иями ями ами иях ях ах ией иям ием иев ев ов ей ой ий ый ам ям ом ем ия ие ии ью ию ого его ому ему ыми ими ым им ых их "
                  "ая яя ое ее ую юю ы и а я о е у ю ь й".split(), key=len, reverse=True)
_VOWELS = "аеиоуыэюя"
_SMALL = [re.compile(r"(?:(?:[оеуюыи]ш|[оеы]ч|[ео]н|[ео]нь)к|ч?ик)$"), re.compile(r"(?<=[^аеиоуыэюя])к$")]
_SOFT = str.maketrans("чжш", "кгх")
SAME, SMALL, LIKE = 1.0, 0.8, 0.35  # то же слово; то же без «-ик», «-очка»; просто похоже началом


@lru_cache(20000)
def stem(word):
    for e in _ENDINGS:
        rest = len(word) - len(e)
        if word.endswith(e) and (rest >= 3 or rest == 2 and len(e) == 1 and e in _VOWELS):
            word = word[:rest]
            break
    # Беглая гласная: «окон» и «окно», «замок» и «замка». Без другой гласной слово короткое: «двор», «стол».
    if len(word) >= 4 and word[-2] in "ое" and word[-1] in "нрлкц" and word[-3] not in _VOWELS and any(c in _VOWELS for c in word[:-2]):
        word = word[:-2] + word[-1]
    return word


@lru_cache(20000)
def _root(s):
    for end in _SMALL:
        if 3 <= len(small := end.sub("", s)) < len(s):
            s = small
            break
    return s[:-1] + s[-1].translate(_SOFT)


def _words(text):
    return re.findall(r"[a-zа-я0-9]+", text.lower().replace("ё", "е"))


# Слова, которые есть в любой просьбе и ничего не говорят о том, что искать.
_EMPTY = {stem(w) for w in _words("""
    а и или но же ли бы не ни да нет в во на над под по за из изо к ко о об от до с со у про для при через без около возле рядом это этот эта эту эти этого этой тот та ту те
    то того той там тут здесь вот где куда откуда когда как какой какая какое какие что чего чтобы кто кого мы нас нам я меня мне мной ты тебя тебе вы вас он она они его ее их
    мой моя мое мои моего моей мою моих наш наша наше наши нашу нашего нашей твой твоя свой своя свою себя был была было были есть быть будет все всё весь еще уже только очень
    помнишь помни вспомни вспомнить запомни запомнить забудь забыть скажи расскажи покажи искорка пожалуйста давай место
    построй построить построил построила построили строил строила строили сделай сделать сделал сделала сделали делал делала делали просил просила просили говорил говорила говорили
    вчера сегодня позавчера недавно раньше прошлый""")}


def stems(text):
    """Значащие слова текста по порядку, без повторов."""
    return list(dict.fromkeys(s for s in map(stem, _words(text)) if s not in _EMPTY))


def closeness(a, b):
    """Насколько близки две основы: SAME, SMALL, LIKE или 0."""
    if a == b:
        return SAME
    if a.isdigit() or b.isdigit():
        return 0
    if _root(a) == _root(b):
        return SMALL
    short, common = min(len(a), len(b)), 0
    for x, y in zip(a, b):
        if x != y:
            break
        common += 1
    return LIKE if common >= max(3, short - 1) and abs(len(a) - len(b)) <= 4 else 0


def best(word, among):
    return max((closeness(word, w) for w in among), default=0)
