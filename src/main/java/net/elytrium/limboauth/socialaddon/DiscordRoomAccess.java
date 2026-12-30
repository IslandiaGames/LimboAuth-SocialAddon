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
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.managers.channel.concrete.VoiceChannelManager;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.Access;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.Delta;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.MemberRule;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.Room;

final class DiscordRoomAccess {

  private static final long CONNECT = Permission.VOICE_CONNECT.getRawValue();
  private static final long VIEW = Permission.VIEW_CHANNEL.getRawValue();
  private static final String RESTRICTED = "Права участника ограничены администрацией сервера.";
  private final VoiceChannel channel;
  private final Room saved;
  private final long everyone;
  private final long bot;
  private final long owner;
  private final Map<Long, Permissions> current;
  private final Map<Long, Delta> changes = new HashMap<>();
  private final Map<Long, MemberRule> members;
  private final Map<Long, Access> beforeLock;
  private final Map<Long, Access> beforeHide;

  private DiscordRoomAccess(VoiceChannel channel, Room saved) {
    this.channel = channel;
    this.saved = saved;
    this.everyone = channel.getGuild().getIdLong();
    this.bot = channel.getGuild().getSelfMember().getIdLong();
    this.owner = Long.parseUnsignedLong(saved.ownerId());
    this.current = overrides(channel);
    this.members = new HashMap<>(saved.members());
    this.beforeLock = new HashMap<>(saved.beforeLock());
    this.beforeHide = new HashMap<>(saved.beforeHide());
  }

  static Room recover(VoiceChannel channel, Room saved) {
    var pending = saved.pending();
    return pending != null && applied(channel, pending.changes()) ? pending.next() : saved;
  }

  static Plan plan(VoiceChannel channel, Room saved, String action, long target) {
    var edit = new DiscordRoomAccess(channel, saved);
    switch (action) {
      // Resolve both toggles here after recovery, on the serialized room worker.
      case "entry":
        return edit.beforeLock.isEmpty() ? edit.restrict(CONNECT, edit.beforeLock) : edit.restore(CONNECT, edit.beforeLock);
      case "visibility":
        return edit.beforeHide.isEmpty() ? edit.restrict(VIEW, edit.beforeHide) : edit.restore(VIEW, edit.beforeHide);
      case "lock":
        return edit.restrict(CONNECT, edit.beforeLock);
      case "unlock":
        return edit.restore(CONNECT, edit.beforeLock);
      case "hide":
        return edit.restrict(VIEW, edit.beforeHide);
      case "show":
        return edit.restore(VIEW, edit.beforeHide);
      case "allow":
      case "deny":
      case "transfer":
        if (target == 0 || target == edit.bot || target == edit.owner || target == edit.everyone
            || edit.current.containsKey(target) && !edit.current.get(target).member()) {
          return edit.unchanged("Выберите другого участника.");
        }
        if ("transfer".equals(action)) {
          return edit.transfer(target);
        }
        return "allow".equals(action) ? edit.allow(target) : edit.deny(target);
      default:
        return edit.unchanged("Неизвестное действие.");
    }
  }

  private Plan restrict(long bit, Map<Long, Access> original) {
    if (!original.isEmpty()) {
      if (original.keySet().stream().anyMatch(id -> !this.managed(id, bit, original))
          || this.current.entrySet().stream().anyMatch(entry -> (entry.getValue().allow() & bit) != 0
          && !this.exempt(entry.getKey()) && !this.invited(entry.getKey()))) {
        return this.unchanged(bit == CONNECT ? "Права изменились. Сначала откройте комнату." : "Права изменились. Сначала покажите комнату.");
      }
      return this.unchanged(bit == CONNECT ? "Комната уже закрыта." : "Комната уже скрыта.");
    }
    if (this.read(this.owner, bit).denied() || this.read(this.bot, bit).denied()) {
      return this.unchanged("Администрация ограничила права владельца или бота.");
    }
    original.put(this.everyone, this.read(this.everyone, bit));
    original.put(this.owner, this.read(this.owner, bit));
    original.put(this.bot, this.read(this.bot, bit));
    // Any explicit role grant supersedes a denial on @everyone. Keep only the room's personal invitations.
    this.current.forEach((id, permissions) -> {
      if ((permissions.allow() & bit) != 0 && !this.invited(id)) {
        original.put(id, this.read(id, bit));
      }
    });
    original.forEach((id, access) -> this.set(id, bit, new Access(access.member(), this.exempt(id), !this.exempt(id))));
    return this.finish(this.owner, bit == CONNECT ? "Вход в комнату закрыт." : "Комната скрыта.");
  }

  private Plan restore(long bit, Map<Long, Access> original) {
    if (original.isEmpty()) {
      return this.unchanged(bit == CONNECT ? "Комната уже открыта." : "Комната уже видна.");
    }
    original.forEach((id, previous) -> {
      // Only undo the individual permission bit still bearing our override.
      if (this.managed(id, bit, original)) {
        this.set(id, bit, previous);
      }
    });
    original.clear();
    return this.finish(this.owner, bit == CONNECT ? "Вход в комнату открыт." : "Комната снова видна.");
  }

  private boolean exempt(long id) {
    return id == this.owner || id == this.bot;
  }

  private boolean invited(long id) {
    var rule = this.members.get(id);
    return rule != null && rule.granted();
  }

  private boolean managed(long id, long bit, Map<Long, Access> original) {
    var permission = this.read(id, bit);
    return original.containsKey(id) && permission.allowed() == this.exempt(id) && permission.denied() != this.exempt(id);
  }

  private Access baseline(long id, long bit, Map<Long, Access> original) {
    return this.managed(id, bit, original) ? original.get(id) : this.read(id, bit);
  }

  private Plan allow(long target) {
    var previous = this.members.get(target);
    var visibility = this.baseline(target, VIEW, this.beforeHide);
    boolean roomBan = previous != null && !previous.granted() && !previous.deniedBefore();
    if (visibility.denied() || !roomBan && this.baseline(target, CONNECT, this.beforeLock).denied()) {
      return this.unchanged(RESTRICTED);
    }
    boolean visibleBefore = this.invited(target) ? previous.visibleBefore() : visibility.allowed();
    this.members.put(target, new MemberRule(true, visibleBefore, false));
    this.beforeLock.remove(target);
    this.beforeHide.remove(target);
    this.set(target, CONNECT | VIEW, new Access(true, true, false));
    return this.finish(this.owner, "Участник может видеть комнату и входить в неё.");
  }

  private Plan deny(long target) {
    // A moderator may have blocked entry after the invitation. Revoke the invitation without taking ownership of that ban.
    boolean deniedBefore = this.baseline(target, CONNECT, this.beforeLock).denied();
    if (deniedBefore && !this.invited(target)) {
      return this.unchanged("Вход для этого участника уже запрещён.");
    }
    if (this.invited(target) && this.read(target, VIEW).allowed()) {
      // Revoke only the extra visibility supplied with an invitation.
      boolean visibleBefore = this.members.get(target).visibleBefore();
      var previous = new Access(true, visibleBefore, false);
      if (visibleBefore && !this.beforeHide.isEmpty()) {
        this.beforeHide.put(target, previous);
        this.set(target, VIEW, new Access(true, false, true));
      } else {
        this.set(target, VIEW, previous);
      }
    }
    this.members.put(target, new MemberRule(false, false, deniedBefore));
    this.beforeLock.remove(target);
    this.set(target, CONNECT, new Access(true, false, true));
    return this.finish(this.owner, "Вход в комнату для участника запрещён.");
  }

  private Plan transfer(long target) {
    if (this.baseline(target, CONNECT, this.beforeLock).denied() || this.baseline(target, VIEW, this.beforeHide).denied()) {
      return this.unchanged(RESTRICTED);
    }
    this.moveExemption(target, CONNECT, this.beforeLock);
    this.moveExemption(target, VIEW, this.beforeHide);
    return this.finish(target, "Управление комнатой передано.");
  }

  private void moveExemption(long target, long bit, Map<Long, Access> original) {
    if (original.isEmpty()) {
      return;
    }
    if (this.managed(this.owner, bit, original) && !this.invited(this.owner)) {
      this.set(this.owner, bit, new Access(true, false, true));
    } else {
      original.remove(this.owner);
    }
    if (this.read(target, bit).allowed()) {
      original.remove(target);
    } else {
      original.put(target, this.baseline(target, bit, original));
      this.set(target, bit, new Access(true, true, false));
    }
  }

  private Access read(long id, long bit) {
    var permission = this.current.get(id);
    return permission == null ? new Access(id != this.everyone, false, false)
        : new Access(permission.member(), (permission.allow() & bit) != 0, (permission.deny() & bit) != 0);
  }

  private void set(long id, long bits, Access value) {
    var currentEntry = this.current.getOrDefault(id, Permissions.EMPTY);
    var allow = value.allowed() ? bits : 0;
    var deny = value.denied() ? bits : 0;
    if ((currentEntry.allow() & bits) == allow && (currentEntry.deny() & bits) == deny) {
      return;
    }
    this.changes.merge(id, new Delta(value.member(), bits, allow, deny), (first, second) -> new Delta(first.member(),
        first.mask() | second.mask(), first.allow() | second.allow(), first.deny() | second.deny()));
  }

  private Plan finish(long newOwner, String message) {
    var next = new Room(this.saved.guildId(), Long.toUnsignedString(newOwner), this.beforeLock, this.beforeHide, this.members, null);
    var prepared = this.changes.isEmpty() ? this.saved : this.saved.prepare(next, this.changes);
    return new Plan(this.channel, prepared, next, message, this.current, Map.copyOf(this.changes));
  }

  private Plan unchanged(String message) {
    return new Plan(this.channel, this.saved, this.saved, message, this.current, Map.of());
  }

  private record Permissions(boolean member, long allow, long deny) {

    private static final Permissions EMPTY = new Permissions(false, 0, 0);
  }

  private static Map<Long, Permissions> overrides(VoiceChannel channel) {
    var result = new HashMap<Long, Permissions>();
    for (var entry : channel.getPermissionOverrides()) {
      result.put(entry.getIdLong(), new Permissions(entry.isMemberOverride(), entry.getAllowedRaw(), entry.getDeniedRaw()));
    }
    return Map.copyOf(result);
  }

  private static boolean applied(VoiceChannel channel, Map<Long, Delta> changes) {
    var current = overrides(channel);
    for (var entry : changes.entrySet()) {
      var target = entry.getValue();
      var actual = current.getOrDefault(entry.getKey(), Permissions.EMPTY);
      if ((actual.allow() & target.mask()) != target.allow() || (actual.deny() & target.mask()) != target.deny()) {
        return false;
      }
    }
    return true;
  }

  record Plan(VoiceChannel channel, Room prepared, Room next, String message, Map<Long, Permissions> initial, Map<Long, Delta> changes) {

    boolean matches(VoiceChannel actual) {
      return applied(actual, this.changes);
    }

    VoiceChannelManager change() {
      if (this.changes.isEmpty()) {
        return null;
      }
      var manager = this.channel.getManager();
      this.changes.forEach((id, target) -> {
        var current = this.initial.getOrDefault(id, Permissions.EMPTY);
        long allow = (current.allow() & ~target.mask()) | target.allow();
        long deny = (current.deny() & ~target.mask()) | target.deny();
        if ((allow | deny) == 0) {
          manager.removePermissionOverride(id);
        } else if (target.member()) {
          manager.putMemberPermissionOverride(id, allow, deny);
        } else {
          manager.putRolePermissionOverride(id, allow, deny);
        }
      });
      // JDA submits the entire override list, even when only one person is edited.
      manager.addCheck(() -> this.initial.equals(overrides(this.channel)));
      return manager;
    }
  }
}
