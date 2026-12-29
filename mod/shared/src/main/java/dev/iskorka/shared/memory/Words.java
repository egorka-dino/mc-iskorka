package dev.iskorka.shared.memory;

import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Русские слова в разных формах без словаря: «домик», «домика», «дом» должны находить друг друга. Правила те же, что у личной Искорки
 * (bridge/iskorka/words.py); что они не разошлись, следит tests/test_shared_memory.py.
 */
final class Words {
	/** То же слово; то же без «-ик», «-очка»; просто похоже началом. */
	static final double SAME = 1, SMALL = 0.8, LIKE = 0.35;

	private static final List<String> ENDINGS = Stream.of(("иями ями ами иях ях ах ией иям ием иев ев ов ей ой ий ый ам ям ом ем ия ие ии ью ию ого его ому ему ыми ими ым им ых их "
		+ "ая яя ое ее ую юю ы и а я о е у ю ь й").split(" ")).sorted(Comparator.comparing(e -> -e.length())).toList();
	private static final String VOWELS = "аеиоуыэюя";
	private static final Pattern DIMINUTIVE = Pattern.compile("(?:(?:[оеуюыи]ш|[оеы]ч|[ео]н|[ео]нь)к|ч?ик)$"), SHORT = Pattern.compile("(?<=[^аеиоуыэюя])к$"), WORD = Pattern.compile("[a-zа-я0-9]+");
	private static final int CACHE = 20_000;
	private static final Map<String, String> ROOTS = new LinkedHashMap<>(256, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, String> e) {
			return size() > CACHE;
		}
	};
	/** Слова, которые есть в любой просьбе и ничего не говорят о том, что искать. */
	private static final Set<String> EMPTY = new HashSet<>(words("""
		а и или но же ли бы не ни да нет в во на над под по за из изо к ко о об от до с со у про для при через без около возле рядом это этот эта эту эти этого этой тот та ту те
		то того той там тут здесь вот где куда откуда когда как какой какая какое какие что чего чтобы кто кого мы нас нам я меня мне мной ты тебя тебе вы вас он она они его ее их
		мой моя мое мои моего моей мою моих наш наша наше наши нашу нашего нашей твой твоя свой своя свою себя был была было были есть быть будет все всё весь еще уже только очень
		помнишь помни вспомни вспомнить запомни запомнить забудь забыть скажи расскажи покажи искорка пожалуйста давай место
		построй построить построил построила построили строил строила строили сделай сделать сделал сделала сделали делал делала делали просил просила просили говорил говорила говорили
		вчера сегодня позавчера недавно раньше прошлый""").map(Words::stem).toList());

	private Words() {}

	static String stem(String word) {
		for (String e : ENDINGS) {
			int rest = word.length() - e.length();
			if (word.endsWith(e) && (rest >= 3 || rest == 2 && e.length() == 1 && VOWELS.contains(e))) {
				word = word.substring(0, rest);
				break;
			}
		}
		// Беглая гласная: «окон» и «окно», «замок» и «замка». Без другой гласной слово короткое: «двор», «стол».
		int n = word.length();
		if (n >= 4 && "ое".indexOf(word.charAt(n - 2)) >= 0 && "нрлкц".indexOf(word.charAt(n - 1)) >= 0 && !vowel(word.charAt(n - 3)) && word.chars().limit(n - 2).anyMatch(Words::vowel))
			return word.substring(0, n - 2) + word.charAt(n - 1);
		return word;
	}

	private static boolean vowel(int c) {
		return VOWELS.indexOf(c) >= 0;
	}

	private static String root(String stem) {
		synchronized (ROOTS) {
			return ROOTS.computeIfAbsent(stem, s -> {
				for (Pattern end : List.of(DIMINUTIVE, SHORT)) {
					String small = end.matcher(s).replaceFirst("");
					if (small.length() >= 3 && small.length() < s.length()) {
						s = small;
						break;
					}
				}
				int last = "чжш".indexOf(s.charAt(s.length() - 1));
				return last < 0 ? s : s.substring(0, s.length() - 1) + "кгх".charAt(last);
			});
		}
	}

	private static Stream<String> words(String text) {
		return WORD.matcher(text.toLowerCase(Locale.ROOT).replace('ё', 'е')).results().map(MatchResult::group);
	}

	/** Значащие слова текста по порядку, без повторов. */
	static Set<String> stems(String text) {
		Set<String> out = new LinkedHashSet<>();
		words(text).map(Words::stem).filter(s -> !EMPTY.contains(s)).forEach(out::add);
		return out;
	}

	/** Насколько близки две основы: SAME, SMALL, LIKE или 0. */
	static double closeness(String a, String b) {
		if (a.equals(b)) return SAME;
		if (number(a) || number(b)) return 0;
		if (root(a).equals(root(b))) return SMALL;
		int shorter = Math.min(a.length(), b.length()), common = 0;
		while (common < shorter && a.charAt(common) == b.charAt(common)) common++;
		return common >= Math.max(3, shorter - 1) && Math.abs(a.length() - b.length()) <= 4 ? LIKE : 0;
	}

	private static boolean number(String s) {
		return s.chars().allMatch(Character::isDigit);
	}

	static double best(String word, Set<String> among) {
		if (among.contains(word)) return SAME;
		double most = 0;
		for (String w : among) most = Math.max(most, closeness(word, w));
		return most;
	}
}
