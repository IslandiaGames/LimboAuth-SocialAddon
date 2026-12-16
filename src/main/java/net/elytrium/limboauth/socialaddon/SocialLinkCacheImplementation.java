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
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;

/** One request per connection and provider. All UI credentials are single-use and distinct from each other. */
final class SocialLinkCacheImplementation implements SocialLinkCache {

  private static final Duration FRESHNESS = Duration.ofMinutes(5);
  private static final int TOKEN_BYTES = 32;
  private static final int MAX_WEB_LINKS = 2048;
  private final SecureRandom random = new SecureRandom();
  private final Clock clock;
  private final Map<String, WebInvite> web = new HashMap<>();
  private final Map<UUID, Session> connections = new HashMap<>();
  private final Map<Slot, String> credentials = new HashMap<>();
  private final Map<String, Invitation> invites = new HashMap<>();
  private final Map<String, Request> awaitingBot = new HashMap<>();
  private final Map<String, Request> awaitingGame = new HashMap<>();
  private boolean closed;

  private record WebInvite(String nick, Contact contact, Instant expires) { }

  private record Slot(UUID id, DatabaseField field) { }

  private record Invitation(Session session, DatabaseField field) { }

  SocialLinkCacheImplementation(final Clock clock) {
    this.clock = clock;
  }

  @Override
  public synchronized Optional<String> offerWeb(final String nick, final Contact contact) {
    final Instant now = this.clock.instant();
    this.web.values().removeIf(invite -> !now.isBefore(invite.expires())
        || invite.contact().field() == contact.field() && invite.contact().id() == contact.id());
    if (this.closed || this.web.size() >= MAX_WEB_LINKS) {
      return Optional.empty();
    }
    final String token = this.credential();
    this.web.put(token, new WebInvite(nick, contact, now.plus(FRESHNESS)));
    return Optional.of(token);
  }

  @Override
  public synchronized Contact web(final String nick, final String token, final boolean consume) {
    final var invite = this.web.get(token);
    if (invite == null || !invite.nick().equals(nick) || !this.clock.instant().isBefore(invite.expires())) {
      throw new IllegalArgumentException("Invalid web invitation");
    }
    if (consume) {
      this.web.remove(token);
    }
    return invite.contact();
  }

  @Override
  public synchronized void admit(final Player player, final boolean allowed, final boolean discordEnabled, final OptionalLong approvalVersion) {
    if (this.closed || !player.isActive()) {
      return;
    }
    final Instant expires = allowed || discordEnabled && approvalVersion.isPresent() ? this.clock.instant().plus(FRESHNESS) : Instant.MIN;
    final var session = new Session(player, player.getUniqueId(), expires, discordEnabled, approvalVersion);
    this.clear(session.id());
    this.connections.put(session.id(), session);
  }

  @Override
  public synchronized boolean admitted(final Player player) {
    final var session = this.connections.get(player.getUniqueId());
    return session != null && session.player() == player && player.isActive();
  }

  @Override
  public synchronized Optional<String> issue(final Player player, final DatabaseField field) {
    final var session = this.connections.get(player.getUniqueId());
    if (session == null || session.player() != player || !this.current(session)
        || (field == DatabaseField.DISCORD_ID ? !session.discordEnabled() : session.approvalVersion().isPresent())) {
      return Optional.empty();
    }
    final var slot = new Slot(session.id(), field);
    this.cancel(slot);
    final String token = this.credential();
    this.credentials.put(slot, token);
    this.invites.put(token, new Invitation(session, field));
    return Optional.of(token);
  }

  @Override
  public synchronized Session previewDiscord(final String token) {
    return this.invitation(token, DatabaseField.DISCORD_ID).session();
  }

  private Invitation invitation(final String token, final DatabaseField field) {
    final var invite = this.invites.get(token);
    if (invite == null || invite.field() != field || !this.current(invite.session())) {
      throw new IllegalArgumentException("Invalid invitation");
    }
    return invite;
  }

  @Override
  public synchronized Request reserve(final String token, final Contact contact, final OptionalLong approvedVersion) {
    final var invite = this.invitation(token, contact.field());
    // The authenticated bridge reports approval only after the existing account channel has confirmed this pair.
    if (!invite.session().approvalVersion().equals(approvedVersion)) {
      throw new IllegalArgumentException("Discord confirmation required");
    }
    this.invites.remove(token);
    final var request = new Request(invite.session(), contact, this.credential());
    this.credentials.put(new Slot(invite.session().id(), contact.field()), request.token());
    // Discord already showed both identities and obtained consent in the OAuth flow.
    final var destination = contact.field() == DatabaseField.DISCORD_ID ? this.awaitingGame : this.awaitingBot;
    destination.put(request.token(), request);
    return request;
  }

  @Override
  public synchronized Request decideBot(final String token, final DatabaseField field, final long id, final boolean approve) {
    final var request = this.awaitingBot.get(token);
    if (request == null || field != request.contact().field() || id != request.contact().id() || !this.current(request.session())) {
      throw new IllegalArgumentException("Invalid provider confirmation");
    }
    final var slot = new Slot(request.session().id(), field);
    this.cancel(slot);
    if (!approve) {
      return request;
    }
    final var confirmed = new Request(request.session(), request.contact(), this.credential());
    this.credentials.put(slot, confirmed.token());
    this.awaitingGame.put(confirmed.token(), confirmed);
    return confirmed;
  }

  @Override
  public synchronized Request decideGame(final String token, final Player player) {
    final var request = this.awaitingGame.get(token);
    if (request == null || request.session().player() != player || !this.current(request.session())) {
      throw new IllegalArgumentException("Invalid game confirmation");
    }
    this.cancel(new Slot(request.session().id(), request.contact().field()));
    return request;
  }

  @Override
  public synchronized boolean current(final Session session) {
    return this.connections.get(session.id()) == session && session.player().isActive()
        && session.id().equals(session.player().getUniqueId()) && this.clock.instant().isBefore(session.expires());
  }

  @Override
  public synchronized void restrict(final UUID id) {
    this.clear(id);
    this.connections.computeIfPresent(id, (key, session) -> new Session(session.player(), key, Instant.MIN, false, OptionalLong.empty()));
  }

  @Override
  public synchronized void disconnect(final Player player) {
    final var session = this.connections.get(player.getUniqueId());
    if (session != null && session.player() == player) {
      this.connections.remove(session.id());
      this.clear(session.id());
    }
  }

  private void clear(final UUID id) {
    for (final var field : DatabaseField.values()) {
      this.cancel(new Slot(id, field));
    }
  }

  private void cancel(final Slot slot) {
    final String previous = this.credentials.remove(slot);
    if (previous != null) {
      this.invites.remove(previous);
      this.awaitingBot.remove(previous);
      this.awaitingGame.remove(previous);
    }
  }

  private String credential() {
    final byte[] bytes = new byte[TOKEN_BYTES];
    this.random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  @Override
  public synchronized void close() {
    this.closed = true;
    this.connections.clear();
    this.credentials.clear();
    this.web.clear();
    this.invites.clear();
    this.awaitingBot.clear();
    this.awaitingGame.clear();
  }
}
