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

import java.util.HashMap;
import java.util.Map;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.VoiceChannel;
import net.dv8tion.jda.api.managers.channel.concrete.VoiceChannelManager;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.Access;

final class DiscordRoomAccess {

  private static final long CONNECT = Permission.VOICE_CONNECT.getRawValue();

  private DiscordRoomAccess() {
  }

  // An explicit grant on any role or member takes precedence over an @everyone denial.
  static Map<Long, Access> capture(VoiceChannel channel, long owner) {
    var guild = channel.getGuild();
    var changes = new HashMap<Long, Access>();
    changes.put(guild.getIdLong(), new Access(false, false, false));
    changes.put(owner, new Access(true, false, false));
    changes.put(guild.getSelfMember().getIdLong(), new Access(true, false, false));
    for (var override : channel.getPermissionOverrides()) {
      boolean allow = (override.getAllowedRaw() & CONNECT) != 0;
      if (allow || changes.containsKey(override.getIdLong())) {
        changes.put(override.getIdLong(), new Access(override.isMemberOverride(), allow, (override.getDeniedRaw() & CONNECT) != 0));
      }
    }
    return Map.copyOf(changes);
  }

  private static Map<Long, PermissionOverride> overrides(VoiceChannel channel) {
    var overrides = new HashMap<Long, PermissionOverride>();
    for (var override : channel.getPermissionOverrides()) {
      overrides.put(override.getIdLong(), override);
    }
    return overrides;
  }

  static boolean matches(VoiceChannel channel, long owner, Map<Long, Access> original, boolean lock) {
    var overrides = overrides(channel);
    long bot = channel.getGuild().getSelfMember().getIdLong();
    for (var entry : original.entrySet()) {
      var current = overrides.get(entry.getKey());
      boolean exempt = entry.getKey() == owner || entry.getKey() == bot;
      boolean allow = current != null && (current.getAllowedRaw() & CONNECT) != 0;
      boolean deny = current != null && (current.getDeniedRaw() & CONNECT) != 0;
      if (allow != (lock ? exempt : entry.getValue().allowed()) || deny != (lock ? !exempt : entry.getValue().denied())) {
        return false;
      }
    }
    return true;
  }

  static VoiceChannelManager change(VoiceChannel channel, long owner, Map<Long, Access> original, boolean lock) {
    var manager = channel.getManager();
    var overrides = overrides(channel);
    long bot = channel.getGuild().getSelfMember().getIdLong();
    for (var entry : original.entrySet()) {
      long id = entry.getKey();
      Access previous = entry.getValue();
      var current = overrides.get(id);
      long allow = current == null ? 0 : current.getAllowedRaw();
      long deny = current == null ? 0 : current.getDeniedRaw();
      boolean exempt = id == owner || id == bot;
      if (!lock && (current == null || ((allow & CONNECT) != 0) != exempt || ((deny & CONNECT) != 0) == exempt)) {
        // A moderator changed this entry while the room was locked.
        continue;
      }
      long nextAllow = (allow & ~CONNECT) | ((lock ? exempt : previous.allowed()) ? CONNECT : 0);
      long nextDeny = (deny & ~CONNECT) | ((lock ? !exempt : previous.denied()) ? CONNECT : 0);
      if (nextAllow == allow && nextDeny == deny) {
        continue;
      }
      if ((nextAllow | nextDeny) == 0) {
        manager.removePermissionOverride(id);
      } else if (previous.member()) {
        manager.putMemberPermissionOverride(id, nextAllow, nextDeny);
      } else {
        manager.putRolePermissionOverride(id, nextAllow, nextDeny);
      }
    }
    return manager;
  }
}
