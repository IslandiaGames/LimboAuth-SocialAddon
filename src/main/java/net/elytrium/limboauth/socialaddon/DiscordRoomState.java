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
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

// Only the voice worker mutates this registry. Channel names are never evidence of ownership.
final class DiscordRoomState {

  private final Map<String, Room> rooms = new HashMap<>();

  record Room(String guildId, String ownerId, Map<Long, Access> beforeLock) {

    Room {
      beforeLock = Map.copyOf(beforeLock);
    }
  }

  record Access(boolean member, boolean allowed, boolean denied) { }

  static DiscordRoomState load(Path file) throws IOException {
    if (Files.notExists(file)) {
      return new DiscordRoomState();
    }
    try (var reader = Files.newBufferedReader(file)) {
      var state = new Gson().fromJson(reader, DiscordRoomState.class);
      if (state == null || state.rooms == null) {
        throw new IOException("Invalid Discord room registry");
      }
      for (var entry : state.rooms.entrySet()) {
        Room room = entry.getValue();
        if (room == null || !valid(entry.getKey()) || !valid(room.guildId()) || !valid(room.ownerId())) {
          throw new IOException("Invalid Discord room");
        }
      }
      return state;
    }
  }

  private static boolean valid(String id) {
    return id != null && id.matches("[1-9][0-9]{0,19}") && Long.parseUnsignedLong(id) != 0;
  }

  Set<String> ids() {
    return Set.copyOf(this.rooms.keySet());
  }

  Room get(String channelId) {
    return this.rooms.get(channelId);
  }

  String owned(String guildId, String ownerId) {
    for (var entry : this.rooms.entrySet()) {
      var room = entry.getValue();
      if (room.guildId().equals(guildId) && room.ownerId().equals(ownerId)) {
        return entry.getKey();
      }
    }
    return "";
  }

  void update(Path file, String channelId, Room room) throws IOException {
    var previous = this.rooms.get(channelId);
    if (room == null) {
      this.rooms.remove(channelId);
    } else {
      this.rooms.put(channelId, room);
    }
    try {
      DiscordState.write(file, this);
    } catch (IOException | RuntimeException error) {
      if (previous != null) {
        this.rooms.put(channelId, previous);
      } else {
        this.rooms.remove(channelId);
      }
      throw error;
    }
  }
}
