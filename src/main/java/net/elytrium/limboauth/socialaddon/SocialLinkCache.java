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

import com.velocitypowered.api.proxy.Player;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;

/** Transitions are atomic. A different player connection never inherits a credential, even with the same UUID. */
interface SocialLinkCache {

  record Session(Player player, UUID id, Instant expires, boolean discordEnabled, OptionalLong approvalVersion) { }

  record Contact(DatabaseField field, long id, String username) {

    public Contact {
      if (id <= 0) {
        throw new IllegalArgumentException("Invalid social identity");
      }
    }

    String display() {
      final String name = switch (this.field) {
        case TELEGRAM_ID -> "Telegram";
        case DISCORD_ID -> "Discord";
        case VK_ID -> "VK";
      };
      return name + " " + (this.username.isEmpty() ? "" : "@" + this.username + " ") + "(ID " + this.id + ")";
    }
  }

  record Request(Session session, Contact contact, String token) { }

  Optional<String> offerWeb(String nick, Contact contact);

  Contact web(String nick, String token, boolean consume);

  void admit(Player player, boolean allowed, boolean discordEnabled, OptionalLong approvalVersion);

  boolean admitted(Player player);

  Optional<String> issue(Player player, DatabaseField field);

  Session previewDiscord(String token);

  default Request reserve(String token, Contact contact) {
    return this.reserve(token, contact, OptionalLong.empty());
  }

  Request reserve(String token, Contact contact, OptionalLong approvedVersion);

  Request decideBot(String token, DatabaseField field, long id, boolean approve);

  Request decideGame(String token, Player player);

  boolean current(Session session);

  void restrict(UUID id);

  void disconnect(Player player);

  void close();
}
