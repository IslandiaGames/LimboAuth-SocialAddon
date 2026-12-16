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

import static net.elytrium.limboauth.socialaddon.DiscordAssignments.await;
import static net.elytrium.limboauth.socialaddon.DiscordAssignments.cosmetic;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.function.BooleanSupplier;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Role;

// Runs on the same single writer as member synchronization. A name match alone never establishes ownership.
final class DiscordRoleCatalog {

  private static final int BATCH_SIZE = 10;
  private static final int DEFAULT_COLOR = 0;

  enum Progress {
    DONE, MORE, BLOCKED
  }

  private DiscordRoleCatalog() {
  }

  static Progress reconcile(Guild guild, DiscordTopRoles desired, DiscordState state, Path file, BooleanSupplier current) throws IOException {
    if (!desired.available()) {
      return Progress.DONE;
    }
    if (!guild.isLoaded() || !current.getAsBoolean()) {
      return Progress.BLOCKED;
    }
    int edits = 0;
    boolean blocked = false;
    String guildId = guild.getId();
    for (var entry : state.topRoles(guildId).entrySet()) {
      if (!current.getAsBoolean() || !guild.isLoaded()) {
        return Progress.BLOCKED;
      }
      String id = entry.getKey();
      String key = entry.getValue();
      var role = guild.getRoleById(id);
      if (role == null) {
        // A moderator deleted the role. Recreate only after a complete cache has confirmed its absence.
        state.retired(guildId, id, key);
        continue;
      }
      var award = desired.awards().get(key);
      if (award != null && award.name().equals(role.getName()) && role.getColor() == null) {
        continue;
      }
      if (!editable(guild, role, current) || award != null && collision(guild, role, award.name())) {
        blocked = true;
        continue;
      }
      if (edits >= BATCH_SIZE) {
        return Progress.MORE;
      }
      if (award == null) {
        var delete = role.delete();
        delete.addCheck(() -> editable(guild, role, current));
        await(delete);
        state.retired(guildId, id, key);
      } else {
        var edit = role.getManager().setName(award.name()).setColor(DEFAULT_COLOR);
        edit.addCheck(() -> editable(guild, role, current) && !collision(guild, role, award.name()));
        await(edit);
      }
      edits++;
    }
    // Count successful creates even before their gateway events arrive, and recheck the live count before dispatch.
    int capacity = DiscordTopRoles.ROLE_LIMIT - guild.getRoles().size();
    var owned = new HashSet<>(state.topRoles(guildId).values());
    for (var entry : desired.awards().entrySet()) {
      if (capacity <= 0) {
        break;
      }
      if (owned.contains(entry.getKey())) {
        continue;
      }
      String name = entry.getValue().name();
      if (!canCreate(guild, name, current)) {
        blocked = true;
        continue;
      }
      if (edits >= BATCH_SIZE) {
        return Progress.MORE;
      }
      var create = guild.createRole().setName(name).setPermissions(0L).setColor(DEFAULT_COLOR).setMentionable(false).setHoisted(false);
      create.addCheck(() -> canCreate(guild, name, current));
      var role = await(create);
      // Persist the returned ID even when a refresh invalidated the request while Discord was processing it.
      state.created(guildId, role.getId(), entry.getKey());
      state.save(file);
      edits++;
      capacity--;
    }
    return blocked ? Progress.BLOCKED : Progress.DONE;
  }

  private static boolean canCreate(Guild guild, String name, BooleanSupplier current) {
    return current.getAsBoolean() && guild.isLoaded() && guild.getSelfMember().hasPermission(Permission.MANAGE_ROLES)
        && guild.getRoles().size() < DiscordTopRoles.ROLE_LIMIT && guild.getRolesByName(name, true).isEmpty();
  }

  private static boolean editable(Guild guild, Role role, BooleanSupplier current) {
    return current.getAsBoolean() && guild.isLoaded() && guild.getRoleById(role.getId()) == role && cosmetic(guild.getSelfMember(), role);
  }

  private static boolean collision(Guild guild, Role role, String name) {
    return guild.getRolesByName(name, true).stream().anyMatch(other -> !other.getId().equals(role.getId()));
  }
}
