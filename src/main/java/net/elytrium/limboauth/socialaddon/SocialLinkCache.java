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
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;

/** Transitions are atomic. A different player connection never inherits a credential, even with the same UUID. */
interface SocialLinkCache {

  Duration LIFETIME = Duration.ofMinutes(5);

  record Session(Player player, UUID id, boolean linkAllowed, boolean discordEnabled, OptionalLong approvalVersion) { }

  record Contact(DatabaseField field, long id, String username) {

    public Contact {
      if (id <= 0) {
        throw new IllegalArgumentException("Invalid social identity");
      }
    }

    String account() {
      return this.username.isEmpty() ? "ID " + this.id : "@" + this.username + " (ID " + this.id + ")";
    }

    String display() {
      final String name = switch (this.field) {
        case TELEGRAM_ID -> "Telegram";
        case DISCORD_ID -> "Discord";
        case VK_ID -> "VK";
      };
      return name + " " + this.account();
    }
  }

  record Request(Session session, Contact contact, String token, Instant expires) { }

  Optional<String> offerWeb(String nick, Contact contact);

  Contact web(String nick, String token, boolean consume);

  void admit(Player player, boolean allowed, boolean discordEnabled, OptionalLong approvalVersion);

  boolean admitted(Player player);

  boolean requiresLogin(Player player);

  boolean beginReauth(Player player);

  void retryReauth(Player player);

  Optional<String> issue(Player player, DatabaseField field);

  Session previewDiscord(String token);

  default Request reserve(String token, Contact contact) {
    return this.reserve(token, contact, OptionalLong.empty());
  }

  Request reserve(String token, Contact contact, OptionalLong approvedVersion);

  Request decideBot(String token, DatabaseField field, long id, boolean approve);

  Request previewApproval(String token);

  Request approve(String token, long version);

  void cancelApproval(String token);

  default Request decideGame(String token, Player player) {
    return this.decideGame(token, player, true);
  }

  Request decideGame(String token, Player player, boolean approve);

  boolean current(Session session);

  boolean current(Request request);

  void advanceVersion(Session session, long version);

  void restrict(UUID id);

  void disconnect(Player player);

  void close();
}
