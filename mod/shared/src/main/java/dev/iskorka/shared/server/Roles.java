package dev.iskorka.shared.server;

import dev.iskorka.Options;
import dev.iskorka.shared.ai.Role;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Кому что разрешено. Решают только настройки и список операторов сервера; спрашивать заново перед каждым делом. */
record Roles(Role everyone, Role operators, Set<String> builders, Set<String> commanders) {
	static Roles of(Options o) {
		return new Roles(Role.of(o.text("role_default")), Role.of(o.text("role_operators")), list(o.text("builders")), list(o.text("commanders")));
	}

	private static Set<String> list(String names) {
		return Stream.of(names.split("[,\\s]+")).filter(s -> !s.isEmpty()).map(s -> s.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
	}

	Role of(UUID id, String name, boolean operator) {
		// Списки только добавляют; оператору достаётся большее из своего и списка.
		Role r = operator ? max(operators, everyone) : everyone;
		if (named(builders, id, name)) r = max(r, Role.BUILD);
		if (named(commanders, id, name)) r = max(r, Role.COMMANDS);
		return r;
	}

	private static Role max(Role a, Role b) {
		return a.compareTo(b) >= 0 ? a : b;
	}

	private static boolean named(Set<String> list, UUID id, String name) {
		return list.contains(name.toLowerCase(Locale.ROOT)) || list.contains(id.toString());
	}
}
