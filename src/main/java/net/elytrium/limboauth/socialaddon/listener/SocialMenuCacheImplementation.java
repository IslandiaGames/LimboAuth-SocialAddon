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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;

/** One monitor protects the connection indexes. A reconnect must never inherit another connection's lookup or checkmarks. */
final class SocialMenuCacheImplementation implements SocialMenuCache {

  private static final long CONTACT_WAIT_NANOS = TimeUnit.MINUTES.toNanos(2);
  // Limbo can consume the initial REGISTER. Mellow retries in PLAY after two seconds.
  private static final long REGISTRATION_GRACE_NANOS = TimeUnit.SECONDS.toNanos(3);
  private static final long STATUS_TTL_NANOS = TimeUnit.MINUTES.toNanos(1);
  private final Map<Player, Long> greetings = new IdentityHashMap<>();
  private final Map<Player, Long> invitations = new IdentityHashMap<>();
  private final Map<Player, Session> sessions = new IdentityHashMap<>();
  private final LongSupplier clock;
  private boolean closed;

  SocialMenuCacheImplementation(final LongSupplier clock) {
    this.clock = clock;
  }

  @Override
  public synchronized void greet(final Player player, final boolean announceLinks) {
    if (this.closed || !player.isActive()) {
      return;
    }
    final var session = this.sessions.computeIfAbsent(player, ignored -> new Session());
    if (session.connected) {
      return;
    }
    session.connected = true;
    final long now = this.clock.getAsLong();
    if (announceLinks) {
      this.greetings.put(player, now + CONTACT_WAIT_NANOS);
    }
    if (!session.mellow) {
      this.invitations.put(player, now + REGISTRATION_GRACE_NANOS);
    }
  }

  @Override
  public synchronized void registeredMellow(final Player player) {
    if (!this.closed && player.isActive()) {
      this.sessions.computeIfAbsent(player, ignored -> new Session()).mellow = true;
      this.invitations.remove(player);
    }
  }

  @Override
  public synchronized List<Player> waitingForClient() {
    return List.copyOf(this.invitations.keySet());
  }

  @Override
  public synchronized boolean claimInvitation(final Player player) {
    final var deadline = this.invitations.get(player);
    final var session = this.sessions.get(player);
    // A menu can be reading links or sending its buttons long after the registration window.
    if (deadline == null || this.clock.getAsLong() - deadline < 0 || this.greetings.containsKey(player)
        || session == null || session.active.isPresent() || session.pending.isPresent()) {
      return false;
    }
    this.invitations.remove(player);
    return true;
  }

  @Override
  public synchronized List<Player> waiting() {
    final long now = this.clock.getAsLong();
    this.greetings.values().removeIf(deadline -> now - deadline >= 0);
    return List.copyOf(this.greetings.keySet());
  }

  @Override
  public synchronized Optional<Lookup> request(final Player player, final Optional<String> alias) {
    final var deadline = this.greetings.remove(player);
    if (this.closed || alias.isEmpty() && (deadline == null || this.clock.getAsLong() - deadline >= 0)) {
      return Optional.empty();
    }
    final var session = this.sessions.computeIfAbsent(player, ignored -> new Session());
    final long expires = alias.isEmpty() ? deadline : this.clock.getAsLong() + CONTACT_WAIT_NANOS;
    session.pending = Optional.of(new Request(alias, expires));
    return session.active.isPresent() ? Optional.empty() : this.start(player, session);
  }

  private Optional<Lookup> start(final Player player, final Session session) {
    final long now = this.clock.getAsLong();
    final var cached = session.snapshot.filter(value -> now - value.expires() < 0).map(Snapshot::linked);
    session.active = Optional.of(new Lookup(player, cached));
    session.invalidated = false;
    return session.active;
  }

  @Override
  public synchronized boolean current(final Lookup lookup) {
    final var session = this.sessions.get(lookup.player());
    return session != null && session.active.orElse(null) == lookup && !session.invalidated;
  }

  @Override
  public synchronized Optional<Request> take(final Lookup lookup, final Optional<Set<DatabaseField>> result) {
    if (!this.current(lookup)) {
      return Optional.empty();
    }
    final var session = this.sessions.get(lookup.player());
    if (lookup.cached().isEmpty() && result.isPresent()) {
      session.snapshot = Optional.of(new Snapshot(Set.copyOf(result.get()), this.clock.getAsLong() + STATUS_TTL_NANOS));
    }
    final var request = session.pending;
    session.pending = Optional.empty();
    return request.filter(value -> this.clock.getAsLong() - value.deadline() < 0);
  }

  @Override
  public synchronized Optional<Lookup> finish(final Lookup lookup) {
    final var session = this.sessions.get(lookup.player());
    if (session == null || session.active.orElse(null) != lookup) {
      return Optional.empty();
    }
    session.active = Optional.empty();
    // A write during a read leaves the menu pending. A command during delivery also needs a fresh set of links.
    return session.pending.isPresent() ? this.start(lookup.player(), session) : Optional.empty();
  }

  @Override
  public synchronized Optional<Request> reject(final Lookup lookup) {
    final var session = this.sessions.get(lookup.player());
    if (session == null || session.active.orElse(null) != lookup) {
      return Optional.empty();
    }
    final var request = session.pending;
    session.active = Optional.empty();
    session.pending = Optional.empty();
    return request;
  }

  @Override
  public synchronized void invalidate(final Player player) {
    final var session = this.sessions.get(player);
    if (session != null) {
      session.snapshot = Optional.empty();
      session.invalidated = true;
    }
  }

  @Override
  public synchronized void disconnect(final Player player) {
    this.greetings.remove(player);
    this.invitations.remove(player);
    this.sessions.remove(player);
  }

  @Override
  public synchronized void close() {
    this.closed = true;
    this.greetings.clear();
    this.invitations.clear();
    this.sessions.clear();
  }

  private record Snapshot(Set<DatabaseField> linked, long expires) { }

  private static final class Session {

    private Optional<Snapshot> snapshot = Optional.empty();
    private Optional<Lookup> active = Optional.empty();
    private Optional<Request> pending = Optional.empty();
    private boolean connected;
    private boolean mellow;
    private boolean invalidated;
  }
}
