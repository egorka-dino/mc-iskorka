"""Долгая память общей Искорки: слова она понимает так же, как личная. Остальное проверяют тесты на Java рядом с ней."""
import os
import subprocess
import sys
from itertools import product
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "bridge"))
from iskorka.words import closeness, stems  # noqa: E402

JAVA = Path(os.environ.get("JAVA_HOME") or next(iter(ROOT.glob(".tools/jdk-*/Contents/Home")), "/нет"))
TEXT = """тут моя секретная база у реки, рядом сундук с алмазами и ферма овец; домик домика дома домов из берёзы
окно окон окна замок замка костёр костры деревня деревень кошка кошек котёл котла кот мостик мосты лодочка лодка дорожка дороги
речка река рекой сундучок ключ ключик книжка книга башня башенка 120 12 ёлка ёлочка синяя красного большими построй вспомни вчера
портал в незер, железный голем, маяк маяка, поезд поезда, рельсы, шахта шахты, пещерка пещера, зелье зелья, конь коня лошадка лошади Steve x9"""
MAIN = """package dev.iskorka.shared.memory;
import java.nio.charset.StandardCharsets;
import java.util.List;
class Same { public static void main(String[] a) throws Exception {
	var out = new java.io.PrintStream(System.out, true, StandardCharsets.UTF_8);
	List<String> s = List.copyOf(Words.stems(new String(System.in.readAllBytes(), StandardCharsets.UTF_8)));
	out.println(String.join(" ", s));
	for (String x : s) for (String y : s) out.println(Words.closeness(x, y));
} }"""


@pytest.mark.skipif(not (JAVA / "bin/javac").exists(), reason="нет Java: сначала tools/setup.sh")
def test_both_understand_words_alike(tmp_path):
    (tmp_path / "Same.java").write_text(MAIN)
    subprocess.run([JAVA / "bin/javac", "-encoding", "UTF-8", "-d", tmp_path, tmp_path / "Same.java", ROOT / "mod/shared/src/main/java/dev/iskorka/shared/memory/Words.java"], check=True)
    first, *near = subprocess.run([JAVA / "bin/java", "-cp", tmp_path, "dev.iskorka.shared.memory.Same"], input=TEXT.encode(), capture_output=True, check=True).stdout.decode().splitlines()
    ours = list(dict.fromkeys(stems(TEXT)))
    assert sorted(first.split()) == sorted(ours) and len(ours) > 50
    order = first.split()
    assert [float(x) for x in near] == [closeness(a, b) for a, b in product(order, order)]
