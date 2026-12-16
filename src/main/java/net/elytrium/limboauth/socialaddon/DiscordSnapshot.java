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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

record DiscordSnapshot(String guildId, long version, Set<String> roleIds, Set<String> privilegeRoleIds, Map<String, Assignment> members) {

  record Link(String discordId, String nickname) { }

  record Assignment(Set<String> roleIds, String nickname) { }

  // A partial or malformed response must never be treated as an instruction to revoke roles.
  static DiscordSnapshot parse(JsonObject body, Map<String, Link> links) {
    String guildId = id(body.get("guildId"));
    var number = body.get("version");
    if (number == null || !number.isJsonPrimitive() || !number.getAsJsonPrimitive().isNumber() || !number.getAsString().matches("[0-9]+")) {
      throw new IllegalArgumentException("Invalid Discord version");
    }
    final long version = Long.parseLong(number.getAsString());
    var roles = roles(body.get("roleIds"));
    // Older Staff versions do not identify the rule type and cannot authorize privileged grants.
    Set<String> privileges = body.has("privilegeRoleIds") ? roles(body.get("privilegeRoleIds")) : Set.of();
    if (!roles.containsAll(privileges)) {
      throw new IllegalArgumentException("Unknown Discord privilege role");
    }
    var members = body.get("members");
    if (roles.contains(guildId) || members == null || !members.isJsonArray() || members.getAsJsonArray().size() != links.size()) {
      throw new IllegalArgumentException("Incomplete Discord snapshot");
    }
    Map<String, Assignment> assignments = new HashMap<>();
    for (var element : members.getAsJsonArray()) {
      var member = element.getAsJsonObject();
      String discordId = id(member.get("discordId"));
      var link = links.get(discordId);
      String nickname = string(member.get("nickname"));
      var assigned = roles(member.get("roleIds"));
      if (link == null || !nickname.isEmpty() && !nickname.equalsIgnoreCase(link.nickname())
          || !roles.containsAll(assigned) || assignments.put(discordId, new Assignment(assigned, nickname)) != null) {
        throw new IllegalArgumentException("Invalid Discord assignment");
      }
    }
    return new DiscordSnapshot(guildId, version, roles, privileges, Map.copyOf(assignments));
  }

  private static Set<String> roles(JsonElement array) {
    if (array == null || !array.isJsonArray() || array.getAsJsonArray().size() > 250) {
      throw new IllegalArgumentException("Invalid Discord roles");
    }
    Set<String> result = new HashSet<>();
    for (var element : array.getAsJsonArray()) {
      if (!result.add(id(element))) {
        throw new IllegalArgumentException("Duplicate Discord role");
      }
    }
    return Set.copyOf(result);
  }

  static String id(JsonElement value) {
    String id = string(value);
    if (!id.matches("[1-9][0-9]{0,19}") || Long.parseUnsignedLong(id) == 0) {
      throw new IllegalArgumentException("Invalid Discord ID");
    }
    return id;
  }

  static String string(JsonElement value) {
    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
      throw new IllegalArgumentException("Missing Discord field");
    }
    return value.getAsString();
  }
}
