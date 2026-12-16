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

import com.google.gson.Gson;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

final class DiscordState {

  private static final Gson JSON = new Gson();
  private long version = -1;
  private final Map<String, Map<String, Managed>> guilds = new HashMap<>();
  // Guild -> Discord role ID -> stable Staff key. Existing member-only files start with no owned roles.
  private final Map<String, Map<String, String>> topRoles = new HashMap<>();

  record Managed(Set<String> roles, Nickname nickname) {

    static final Managed EMPTY = new Managed(Set.of(), null);
  }

  // While a request is in flight, both the expected old value and the requested value are valid after a crash.
  record Nickname(String original, String assigned, String pendingFrom, boolean overridden) { }

  record Rename(Nickname before, Nickname after, String change) {

    static Rename plan(Nickname saved, String current, String requested) {
      if (saved != null && (saved.overridden() || !current.equals(saved.assigned()) && !current.equals(saved.pendingFrom()))) {
        // Once the member or a moderator has edited the nickname, wait for a fresh opt-in.
        var manual = requested.isEmpty() ? null : new Nickname("", "", null, true);
        return new Rename(manual, manual, null);
      }
      String original = saved == null ? current : saved.original();
      String target = requested.isEmpty() ? original : requested;
      var after = requested.isEmpty() ? null : new Nickname(original, target, null, false);
      if (current.equals(target)) {
        return new Rename(after, after, null);
      }
      return new Rename(new Nickname(original, target, current, false), after, target);
    }
  }

  static DiscordState load(Path file) throws IOException {
    if (Files.notExists(file)) {
      return new DiscordState();
    }
    try (var reader = Files.newBufferedReader(file)) {
      var state = JSON.fromJson(reader, DiscordState.class);
      if (state == null || state.guilds == null || state.version < 0) {
        throw new IOException("Invalid Discord state");
      }
      state.validateTopRoles();
      return state;
    }
  }

  private void validateTopRoles() throws IOException {
    if (this.topRoles == null || !this.guilds.keySet().containsAll(this.topRoles.keySet())) {
      throw new IOException("Invalid Discord leaderboard state");
    }
    var ids = new HashSet<String>();
    for (var entry : this.topRoles.entrySet()) {
      var roles = entry.getValue();
      if (roles == null || roles.size() > DiscordTopRoles.ROLE_LIMIT || new HashSet<>(roles.values()).size() != roles.size()) {
        throw new IOException("Inconsistent Discord leaderboard registry");
      }
      for (var role : roles.entrySet()) {
        String id = role.getKey();
        if (!id.matches("[1-9][0-9]{0,19}") || id.equals(entry.getKey()) || !ids.add(id) || !DiscordTopRoles.validKey(role.getValue())) {
          throw new IOException("Invalid Discord leaderboard ownership");
        }
      }
    }
  }

  Map<String, String> topRoles(String guildId) {
    return Map.copyOf(this.topRoles.getOrDefault(guildId, Map.of()));
  }

  void created(String guildId, String roleId, String key) {
    var roles = this.topRoles.computeIfAbsent(guildId, ignored -> new HashMap<>());
    if (roles.containsValue(key) || roles.putIfAbsent(roleId, key) != null) {
      throw new IllegalStateException("Conflicting Discord leaderboard ownership");
    }
  }

  void retired(String guildId, String roleId, String key) {
    this.topRoles.get(guildId).remove(roleId, key);
  }

  void save(Path file) throws IOException {
    write(file, this);
  }

  static void write(Path file, Object state) throws IOException {
    Path directory = file.toAbsolutePath().getParent();
    if (directory == null) {
      throw new IOException("Expected a file for the Discord state");
    }
    Files.createDirectories(directory);
    Path temporary = Files.createTempFile(directory, "discord-state-", ".tmp");
    try {
      try (var writer = Files.newBufferedWriter(temporary)) {
        JSON.toJson(state, writer);
      }
      Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temporary);
    }
  }

  void accept(DiscordSnapshot snapshot) {
    if (snapshot.version() < this.version) {
      throw new IllegalStateException("Stale Discord snapshot");
    }
    this.version = snapshot.version();
    this.guilds.computeIfAbsent(snapshot.guildId(), key -> new HashMap<>());
  }

  Set<String> guildIds() {
    return Set.copyOf(this.guilds.keySet());
  }

  Map<String, Managed> members(String guildId) {
    return this.guilds.get(guildId);
  }

  void removeIfEmpty(String guildId) {
    if (this.members(guildId).isEmpty() && this.topRoles(guildId).isEmpty()) {
      this.topRoles.remove(guildId);
      this.guilds.remove(guildId);
    }
  }
}
