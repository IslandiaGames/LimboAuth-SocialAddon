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

package net.elytrium.limboauth.socialaddon.listener;

import com.velocitypowered.api.proxy.Player;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;

/** A connection owns at most one menu lookup. A command replaces any greeting or command still awaiting that read. */
interface SocialMenuCache {

  record Request(Optional<String> alias, long deadline) { }

  record Lookup(Player player, Optional<Set<DatabaseField>> cached) { }

  void greet(Player player, boolean announceLinks);

  void registeredMellow(Player player);

  List<Player> waitingForClient();

  boolean claimInvitation(Player player);

  List<Player> waiting();

  Optional<Lookup> request(Player player, Optional<String> alias);

  boolean current(Lookup lookup);

  Optional<Request> take(Lookup lookup, Optional<Set<DatabaseField>> result);

  Optional<Lookup> finish(Lookup lookup);

  Optional<Request> reject(Lookup lookup);

  void invalidate(Player player);

  void disconnect(Player player);

  void close();
}
