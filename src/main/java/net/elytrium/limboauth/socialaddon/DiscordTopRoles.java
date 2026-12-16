/*
 * Copyright (C) 2022 - 2025 Elytrium
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package net.elytrium.limboauth.socialaddon;

import com.google.gson.JsonObject;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

record DiscordTopRoles(boolean available, Map<String, Award> awards) {

  static final int ROLE_LIMIT = 230;
  static final DiscordTopRoles UNAVAILABLE = new DiscordTopRoles(false, Map.of());
  static final DiscordTopRoles EMPTY = new DiscordTopRoles(true, Map.of());
  private static final Pattern KEY = Pattern.compile("[a-zA-Z0-9._:-]{1,100}");
  private static final int MAX_NAME = 100;
  // Accept additional modes even when Discord has no room for more roles.
  private static final int MAX_CATALOG_SIZE = 1024;

  record Award(String name, Set<String> memberIds) { }

  record Grants(boolean available, Set<String> automatic, Map<String, Set<String>> members) {

    // An unavailable ranking may preserve an existing grant, but never grant one to an unlinked user.
    void include(String id, Set<String> owned, Set<String> wanted) {
      if (this.available) {
        wanted.addAll(this.members.getOrDefault(id, Set.of()));
      } else {
        owned.stream().filter(this.automatic::contains).forEach(wanted::add);
      }
    }
  }

  static boolean validKey(String value) {
    return value != null && KEY.matcher(value).matches();
  }

  static DiscordTopRoles parse(JsonObject response, Set<String> linked) {
    var input = response.get("topRoles");
    // Only a complete, explicit catalog can retire a role. Older Staff releases omit the field.
    if (input == null || input.isJsonNull()) {
      return UNAVAILABLE;
    }
    if (!input.isJsonArray() || input.getAsJsonArray().size() > MAX_CATALOG_SIZE) {
      throw new IllegalArgumentException("Invalid Discord leaderboard catalog");
    }
    var names = new HashSet<String>();
    var awards = new LinkedHashMap<String, Award>();
    for (var item : input.getAsJsonArray()) {
      var entry = item.getAsJsonObject();
      String key = DiscordSnapshot.string(entry.get("key"));
      String name = DiscordSnapshot.string(entry.get("name"));
      if (!validKey(key) || awards.containsKey(key) || name.isBlank() || name.length() > MAX_NAME || !name.equals(name.strip())
          || name.codePoints().anyMatch(Character::isISOControl) || !names.add(name.toLowerCase(Locale.ROOT))) {
        throw new IllegalArgumentException("Invalid Discord leaderboard role");
      }
      var members = entry.get("memberIds");
      if (members == null || !members.isJsonArray() || members.getAsJsonArray().size() > linked.size()) {
        throw new IllegalArgumentException("Invalid Discord leaderboard member list");
      }
      var ids = new HashSet<String>();
      for (var member : members.getAsJsonArray()) {
        String id = DiscordSnapshot.id(member);
        if (!linked.contains(id) || !ids.add(id)) {
          throw new IllegalArgumentException("Invalid Discord leaderboard member");
        }
      }
      awards.put(key, new Award(name, Set.copyOf(ids)));
    }
    // Keep the priority order from Staff when the last available slots are allocated.
    return new DiscordTopRoles(true, Collections.unmodifiableMap(awards));
  }

  Grants grants(Map<String, String> keysById) {
    var members = new HashMap<String, Set<String>>();
    keysById.forEach((id, key) -> {
      var award = this.awards.get(key);
      if (award != null) {
        for (String member : award.memberIds()) {
          members.computeIfAbsent(member, ignored -> new HashSet<>()).add(id);
        }
      }
    });
    members.replaceAll((id, roles) -> Set.copyOf(roles));
    return new Grants(this.available, Set.copyOf(keysById.keySet()), Map.copyOf(members));
  }
}
