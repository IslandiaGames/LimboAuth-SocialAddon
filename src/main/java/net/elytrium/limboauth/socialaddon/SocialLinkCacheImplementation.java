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
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;

/** One request per connection and provider. All UI credentials are single-use and distinct from each other. */
final class SocialLinkCacheImplementation implements SocialLinkCache {

  private static final int TOKEN_BYTES = 32;
  private static final int MAX_WEB_LINKS = 2048;
  private final SecureRandom random = new SecureRandom();
  private final Clock clock;
  private final Map<String, WebInvite> web = new HashMap<>();
  private final Map<UUID, Session> connections = new HashMap<>();
  private final Set<UUID> reauth = new HashSet<>();
  private final Map<Slot, String> credentials = new HashMap<>();
  private final Map<String, Invitation> invites = new HashMap<>();
  private final Map<String, Pending> requests = new HashMap<>();
  private boolean closed;

  private record WebInvite(String nick, Contact contact, Instant expires) { }

  private record Slot(UUID id, DatabaseField field) { }

  private record Invitation(Session session, DatabaseField field, Instant expires) { }

  private enum Stage {
    BOT, APPROVAL, GAME, COMMIT
  }

  private record Pending(Request request, Stage stage) { }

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
    this.web.put(token, new WebInvite(nick, contact, now.plus(LIFETIME)));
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
    final var session = new Session(player, player.getUniqueId(), allowed || approvalVersion.isPresent(), discordEnabled, approvalVersion);
    this.clear(session.id());
    this.connections.put(session.id(), session);
  }

  @Override
  public synchronized boolean admitted(final Player player) {
    final var session = this.connections.get(player.getUniqueId());
    return session != null && session.player() == player && player.isActive();
  }

  @Override
  public synchronized boolean requiresLogin(final Player player) {
    final var session = this.connections.get(player.getUniqueId());
    return session != null && session.player() == player && player.isActive() && !session.linkAllowed();
  }

  @Override
  public synchronized boolean beginReauth(final Player player) {
    // One explicit reset per connection. A failed request can be retried without reconnecting.
    return this.requiresLogin(player) && this.reauth.add(player.getUniqueId());
  }

  @Override
  public synchronized void retryReauth(final Player player) {
    if (this.requiresLogin(player)) {
      this.reauth.remove(player.getUniqueId());
    }
  }

  @Override
  public synchronized Optional<String> issue(final Player player, final DatabaseField field) {
    final var session = this.connections.get(player.getUniqueId());
    if (session == null || session.player() != player || !this.current(session)
        || field == DatabaseField.DISCORD_ID && !session.discordEnabled()) {
      return Optional.empty();
    }
    final var slot = new Slot(session.id(), field);
    this.cancel(slot);
    final String token = this.credential();
    this.credentials.put(slot, token);
    // All confirmations share the deadline of this link, even if the connection has been active for hours.
    this.invites.put(token, new Invitation(session, field, this.clock.instant().plus(LIFETIME)));
    return Optional.of(token);
  }

  @Override
  public synchronized Session previewDiscord(final String token) {
    return this.invitation(token, DatabaseField.DISCORD_ID).session();
  }

  private Invitation invitation(final String token, final DatabaseField field) {
    final var invite = this.invites.get(token);
    if (invite == null || invite.field() != field || !this.current(invite.session()) || !this.clock.instant().isBefore(invite.expires())) {
      throw new IllegalArgumentException("Invalid invitation");
    }
    return invite;
  }

  @Override
  public synchronized Request reserve(final String token, final Contact contact, final OptionalLong approvedVersion) {
    final var invite = this.invitation(token, contact.field());
    // Discord obtains account approval before reservation. Bots must first identify the consenting contact.
    final boolean discord = contact.field() == DatabaseField.DISCORD_ID;
    if (discord ? !invite.session().approvalVersion().equals(approvedVersion) : approvedVersion.isPresent()) {
      throw new IllegalArgumentException("Invalid account approval");
    }
    return this.transition(invite.session(), contact, invite.expires(), discord ? Stage.GAME : Stage.BOT);
  }

  private Request transition(final Session session, final Contact contact, final Instant expires, final Stage stage) {
    final var slot = new Slot(session.id(), contact.field());
    this.cancel(slot);
    final var request = new Request(session, contact, this.credential(), expires);
    this.credentials.put(slot, request.token());
    this.requests.put(request.token(), new Pending(request, stage));
    return request;
  }

  private Request awaiting(final String token, final Stage stage) {
    final var pending = this.requests.get(token);
    if (pending == null || pending.stage() != stage || !this.current(pending.request())) {
      throw new IllegalArgumentException("Invalid link confirmation");
    }
    return pending.request();
  }

  @Override
  public synchronized Request decideBot(final String token, final DatabaseField field, final long id, final boolean approve) {
    final var request = this.awaiting(token, Stage.BOT);
    if (field != request.contact().field() || id != request.contact().id()) {
      throw new IllegalArgumentException("Invalid provider confirmation");
    }
    if (!approve) {
      this.cancel(new Slot(request.session().id(), field));
      return request;
    }
    final var next = request.session().approvalVersion().isPresent() ? Stage.APPROVAL : Stage.GAME;
    return this.transition(request.session(), request.contact(), request.expires(), next);
  }

  @Override
  public synchronized Request previewApproval(final String token) {
    return this.awaiting(token, Stage.APPROVAL);
  }

  @Override
  public synchronized Request approve(final String token, final long version) {
    final var request = this.previewApproval(token);
    if (!request.session().approvalVersion().equals(OptionalLong.of(version))) {
      throw new IllegalArgumentException("Invalid account approval");
    }
    return this.transition(request.session(), request.contact(), request.expires(), Stage.GAME);
  }

  @Override
  public synchronized void cancelApproval(final String token) {
    final var pending = this.requests.get(token);
    if (pending != null && pending.stage() == Stage.APPROVAL) {
      final var request = pending.request();
      this.cancel(new Slot(request.session().id(), request.contact().field()));
    }
  }

  @Override
  public synchronized Request decideGame(final String token, final Player player, final boolean approve) {
    final var request = this.awaiting(token, Stage.GAME);
    if (request.session().player() != player) {
      throw new IllegalArgumentException("Invalid game confirmation");
    }
    if (approve) {
      // Consume the button but retain ownership so a reissue can still invalidate a queued database write.
      this.requests.put(token, new Pending(request, Stage.COMMIT));
    } else {
      this.cancel(new Slot(request.session().id(), request.contact().field()));
    }
    return request;
  }

  @Override
  public synchronized boolean current(final Session session) {
    return this.connections.get(session.id()) == session && session.linkAllowed() && session.player().isActive()
        && session.id().equals(session.player().getUniqueId());
  }

  @Override
  public synchronized boolean current(final Request request) {
    final var pending = this.requests.get(request.token());
    return pending != null && pending.request() == request && this.current(request.session()) && this.clock.instant().isBefore(request.expires());
  }

  @Override
  public synchronized void advanceVersion(final Session session, final long version) {
    if (!this.current(session) || session.approvalVersion().isEmpty() || version <= session.approvalVersion().getAsLong()) {
      return;
    }
    this.clear(session.id());
    this.connections.put(session.id(), new Session(session.player(), session.id(), true, session.discordEnabled(), OptionalLong.of(version)));
  }

  @Override
  public synchronized void restrict(final UUID id) {
    this.clear(id);
    this.connections.computeIfPresent(id, (key, session) -> new Session(session.player(), key, false, false, OptionalLong.empty()));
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
    this.reauth.remove(id);
    for (final var field : DatabaseField.values()) {
      this.cancel(new Slot(id, field));
    }
  }

  private void cancel(final Slot slot) {
    final String previous = this.credentials.remove(slot);
    if (previous != null) {
      this.invites.remove(previous);
      this.requests.remove(previous);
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
    this.reauth.clear();
    this.credentials.clear();
    this.web.clear();
    this.invites.clear();
    this.requests.clear();
  }
}
