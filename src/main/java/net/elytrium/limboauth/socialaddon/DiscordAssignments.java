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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.requests.RestAction;
import net.elytrium.limboauth.socialaddon.DiscordSnapshot.Assignment;
import net.elytrium.limboauth.socialaddon.DiscordState.Managed;
import net.elytrium.limboauth.socialaddon.DiscordState.Rename;

final class DiscordAssignments {

  private static final Assignment UNLINKED = new Assignment(Set.of(), "");
  private static final long STAFF = Permission.getRaw(Permission.ADMINISTRATOR, Permission.MANAGE_SERVER, Permission.MANAGE_ROLES,
      Permission.MANAGE_CHANNEL, Permission.MANAGE_WEBHOOKS, Permission.MANAGE_EMOTES_AND_STICKERS, Permission.KICK_MEMBERS, Permission.BAN_MEMBERS,
      Permission.NICKNAME_MANAGE, Permission.MODERATE_MEMBERS, Permission.MESSAGE_MANAGE, Permission.MANAGE_THREADS, Permission.VOICE_MUTE_OTHERS,
      Permission.VOICE_DEAF_OTHERS, Permission.VOICE_MOVE_OTHERS, Permission.VIEW_AUDIT_LOGS, Permission.MESSAGE_MENTION_EVERYONE)
      | (1L << 33); // Manage Events is absent from this JDA release.

  private DiscordAssignments() {
  }

  // Legacy Staff reads only assignable, so it must see restricted roles as unavailable.
  record Option(String id, String name, boolean assignable, boolean privilegeOnly) { }

  static List<Option> roles(Guild guild) {
    var bot = guild.getSelfMember();
    return guild.getRoles().stream().map(role -> {
      boolean reachable = manageable(bot, role);
      boolean restricted = reachable && privileged(bot, role);
      return new Option(role.getId(), role.getName(), reachable && !restricted, restricted);
    }).toList();
  }

  private static boolean manageable(Member bot, Role role) {
    return !role.isPublicRole() && !role.isManaged() && bot.hasPermission(Permission.MANAGE_ROLES) && bot.canInteract(role);
  }

  private static boolean privileged(Member bot, Role role) {
    if ((role.getPermissionsRaw() & STAFF) != 0) {
      return true;
    }
    for (var channel : bot.getGuild().getChannels(true)) {
      var override = channel.getPermissionContainer().getPermissionOverride(role);
      if (override != null && (override.getAllowedRaw() & STAFF) != 0) {
        return true;
      }
    }
    return false;
  }

  static boolean assignable(Member bot, Role role, boolean privilege) {
    return manageable(bot, role) && (privilege || !privileged(bot, role));
  }

  static List<Change> prepare(Guild guild, Map<String, Managed> tracked, DiscordSnapshot snapshot) {
    boolean active = guild.getId().equals(snapshot.guildId());
    var ids = new HashSet<>(tracked.keySet());
    if (active) {
      ids.addAll(snapshot.members().keySet());
    }
    // A blocked grant must not enter the recovery file. It could later be granted manually.
    Map<String, Boolean> permissions = new HashMap<>();
    Predicate<String> grantable = roleId -> permissions.computeIfAbsent(roleId, key -> {
      var role = guild.getRoleById(key);
      return role != null && assignable(guild.getSelfMember(), role, snapshot.privilegeRoleIds().contains(key));
    });
    List<Change> changes = new ArrayList<>();
    for (String id : ids) {
      var member = guild.getMemberById(id);
      if (member == null) {
        if (guild.isLoaded()) {
          tracked.remove(id);
        }
        continue;
      }
      if (member.getUser().isBot() || member.isPending()) {
        continue;
      }
      Assignment desired = active ? snapshot.members().getOrDefault(id, UNLINKED) : UNLINKED;
      var change = change(member, tracked.getOrDefault(id, Managed.EMPTY), desired, grantable, snapshot.privilegeRoleIds());
      if (change.needed()) {
        tracked.put(id, change.pending());
        changes.add(change);
      } else {
        change.commit(tracked);
      }
    }
    return changes;
  }

  private static Change change(Member member, Managed stored, Assignment desired, Predicate<String> grantable,
                               Set<String> privilegeRoleIds) {
    var held = member.getRoles().stream().map(Role::getId).collect(Collectors.toSet());
    var owned = new HashSet<>(stored.roles());
    // A manually granted role is never ours, even if a rule would currently grant the same role.
    owned.retainAll(held);
    // A role granted for hours or a leaderboard can acquire staff permissions after the grant.
    var wanted = new HashSet<>(desired.roleIds());
    wanted.removeIf(grantable.negate());
    var remove = new HashSet<>(owned);
    remove.removeAll(wanted);
    var add = new HashSet<>(wanted);
    add.removeAll(held);
    owned.addAll(add);
    var retained = new HashSet<>(owned);
    retained.retainAll(wanted);
    var rename = Rename.plan(stored.nickname(), nickname(member), desired.nickname());
    return new Change(member, remove, add, privilegeRoleIds, rename, new Managed(Set.copyOf(owned), rename.before()),
        new Managed(Set.copyOf(retained), rename.after()));
  }

  private static String nickname(Member member) {
    String value = member.getNickname();
    return value == null ? "" : value;
  }

  record Change(Member member, Set<String> remove, Set<String> add, Set<String> privilegeRoleIds, Rename rename,
                Managed pending, Managed completed) {

    boolean needed() {
      return !this.remove.isEmpty() || !this.add.isEmpty() || this.rename.change() != null;
    }

    private boolean role(String id, boolean grant, BooleanSupplier valid) {
      var guild = this.member.getGuild();
      var role = guild.getRoleById(id);
      if (role == null) {
        return !grant;
      }
      // Removing a tracked grant only requires reachability, even after a rule was deleted.
      BooleanSupplier allowed = () -> valid.getAsBoolean() && (grant
          ? assignable(guild.getSelfMember(), role, this.privilegeRoleIds.contains(id)) : manageable(guild.getSelfMember(), role));
      if (!allowed.getAsBoolean()) {
        return false;
      }
      // Never replace a member's role list: another moderator or bot can edit it concurrently.
      var request = grant ? guild.addRoleToMember(this.member, role) : guild.removeRoleFromMember(this.member, role);
      request.addCheck(allowed);
      await(request);
      return true;
    }

    boolean apply(BooleanSupplier valid) {
      boolean applied = true;
      for (String id : this.remove) {
        applied &= this.role(id, false, valid);
      }
      for (String id : this.add) {
        applied &= this.role(id, true, valid);
      }
      String target = this.rename.change();
      if (target != null) {
        Guild guild = this.member.getGuild();
        Member bot = guild.getSelfMember();
        if (!valid.getAsBoolean() || !bot.hasPermission(Permission.NICKNAME_MANAGE) || !bot.canInteract(this.member)
            || !nickname(this.member).equals(this.rename.before().pendingFrom())) {
          return false;
        }
        var request = guild.modifyNickname(this.member, target.isEmpty() ? null : target);
        request.addCheck(() -> valid.getAsBoolean() && nickname(this.member).equals(this.rename.before().pendingFrom()));
        await(request);
      }
      return applied;
    }

    void commit(Map<String, Managed> tracked) {
      if (Managed.EMPTY.equals(this.completed)) {
        tracked.remove(this.member.getId());
      } else {
        tracked.put(this.member.getId(), this.completed);
      }
    }
  }

  static <T> T await(RestAction<T> request) {
    var future = request.timeout(12, TimeUnit.SECONDS).submit();
    try {
      return future.get(15, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Discord work interrupted", interrupted);
    } catch (ExecutionException | TimeoutException error) {
      future.cancel(true);
      throw new IllegalStateException("Discord operation failed", error);
    }
  }
}
