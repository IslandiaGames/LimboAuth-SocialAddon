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

import java.sql.SQLException;
import java.util.function.BooleanSupplier;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.misc.TransactionManager;

/** The identity bridge is the sole writer of new links on this proxy. Both entry points use the same serialization boundary. */
final class SocialLinkRepository {

  enum Result {
    CREATED,
    ADDED,
    REJECTED
  }

  private final Dao<SocialPlayer, String> socials;

  SocialLinkRepository(final Dao<SocialPlayer, String> socials) {
    this.socials = socials;
  }

  // Reject known conflicts before a reservation invalidates pending account changes.
  boolean available(final String nick, final DatabaseField field, final long id) throws SQLException {
    return this.available(this.socials.queryForId(nick), field, id);
  }

  private boolean available(final SocialPlayer previous, final DatabaseField field, final long id) throws SQLException {
    return id > 0 && (previous == null || !previous.isBlocked() && field.getIdFor(previous) == null)
        && this.socials.queryForEq(field.name(), id).isEmpty();
  }

  synchronized Result bind(final String nick, final DatabaseField field, final long id, final BooleanSupplier current) throws SQLException {
    return TransactionManager.callInTransaction(this.socials.getConnectionSource(), () -> {
      final var previous = this.socials.queryForId(nick);
      if (!this.available(previous, field, id) || !current.getAsBoolean()) {
        return Result.REJECTED;
      }
      if (previous == null) {
        final var created = new SocialPlayer(nick);
        field.setIdFor(created, id);
        return this.socials.create(created) == 1 ? Result.CREATED : Result.REJECTED;
      }
      final var update = this.socials.updateBuilder();
      update.updateColumnValue(field.name(), id);
      update.where().eq(SocialPlayer.LOWERCASE_NICKNAME_FIELD, nick)
          .and().eq(SocialPlayer.BLOCKED_FIELD, false)
          .and().isNull(field.name());
      return update.update() == 1 ? Result.ADDED : Result.REJECTED;
    });
  }
}
