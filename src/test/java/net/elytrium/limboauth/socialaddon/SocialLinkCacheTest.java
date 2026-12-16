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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.velocitypowered.api.proxy.Player;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class SocialLinkCacheTest {

  private static final Instant LOGGED_IN = Instant.parse("2026-02-01T00:00:00Z");
  private final Clock clock = mock(Clock.class);
  private final SocialLinkCache cache = new SocialLinkCacheImplementation(this.clock);
  private final Player owner = player(UUID.randomUUID());
  private final SocialLinkCache.Contact telegram = new SocialLinkCache.Contact(DatabaseField.TELEGRAM_ID, 37, "player");
  private final SocialLinkCache.Contact discord = new SocialLinkCache.Contact(DatabaseField.DISCORD_ID, 38, "player");

  @BeforeEach
  void admit_owner() {
    when(this.clock.instant()).thenReturn(LOGGED_IN);
    this.cache.admit(this.owner, true, true, OptionalLong.empty());
  }

  @Test
  void private_claim_needs_consent_by_the_same_provider_and_then_the_original_game_connection() {
    final String first = this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID).orElseThrow();
    assertThat(first).matches("[A-Za-z0-9_-]{43}");
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(first, this.discord));
    final var pending = this.cache.reserve(first, this.telegram);
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(first, this.telegram));
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideGame(pending.token(), this.owner));
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideBot(pending.token(), DatabaseField.VK_ID, 37, true));
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideBot(pending.token(), DatabaseField.TELEGRAM_ID, 99, true));
    final var approved = this.cache.decideBot(pending.token(), DatabaseField.TELEGRAM_ID, 37, true);
    assertThat(approved.token()).isNotIn(first, pending.token());
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideBot(pending.token(), DatabaseField.TELEGRAM_ID, 37, true));
    final var other = player(this.owner.getUniqueId());
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideGame(approved.token(), other));
    assertThat(this.cache.decideGame(approved.token(), this.owner).contact()).isEqualTo(this.telegram);
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideGame(approved.token(), this.owner));
  }

  @Test
  void decline_reissue_and_expiry_revoke_all_earlier_proofs_without_extending_the_fresh_window() {
    final var prior = this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID).orElseThrow();
    final var current = this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID).orElseThrow();
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(prior, this.telegram));
    final var pending = this.cache.reserve(current, this.telegram);
    this.cache.decideBot(pending.token(), DatabaseField.TELEGRAM_ID, 37, false);
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideBot(pending.token(), DatabaseField.TELEGRAM_ID, 37, true));
    when(this.clock.instant()).thenReturn(LOGGED_IN.plusSeconds(299));
    final String token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    assertThat(this.cache.previewDiscord(token).player()).isSameAs(this.owner);
    final var sent = this.cache.reserve(token, this.discord);
    when(this.clock.instant()).thenReturn(LOGGED_IN.plusSeconds(300));
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideGame(sent.token(), this.owner));
    assertThat(this.cache.issue(this.owner, DatabaseField.VK_ID)).isEmpty();
  }

  @Test
  void login_requires_fresh_evidence_and_oauth_support_and_reconnect_rejects_stale_buttons() {
    final var token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    final var sent = this.cache.reserve(token, this.discord);
    final var other = player(this.owner.getUniqueId());
    this.cache.admit(other, true, false, OptionalLong.empty());
    this.cache.disconnect(this.owner);
    assertThat(this.cache.current(sent.session())).isFalse();
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideGame(sent.token(), other));
    assertThat(this.cache.issue(other, DatabaseField.DISCORD_ID)).isEmpty();
    assertThat(this.cache.issue(other, DatabaseField.TELEGRAM_ID)).isPresent();
    this.cache.restrict(other.getUniqueId());
    assertThat(this.cache.issue(other, DatabaseField.TELEGRAM_ID)).isEmpty();
    this.cache.admit(other, false, true, OptionalLong.empty());
    assertThat(this.cache.issue(other, DatabaseField.DISCORD_ID)).isEmpty();
    this.cache.disconnect(other);
    assertThat(this.cache.admitted(other)).isFalse();
  }

  @Test
  void discord_approval_matches_the_session_version_and_still_requires_single_use_game_consent() {
    final var version = OptionalLong.of(7L);
    this.cache.admit(this.owner, false, true, version);
    final var token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    assertThat(this.cache.previewDiscord(token).approvalVersion()).isEqualTo(version);
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(token, this.discord));
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(token, this.discord, OptionalLong.of(6L)));
    final var pending = this.cache.reserve(token, this.discord, version);
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(token, this.discord, version));
    assertThat(this.cache.decideGame(pending.token(), this.owner)).isEqualTo(pending);
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.decideGame(pending.token(), this.owner));
  }

  @Test
  void approval_does_not_extend_the_login_window_or_survive_a_change_to_account_security() {
    final var version = OptionalLong.of(0L);
    this.cache.admit(this.owner, false, true, version);
    final var previous = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    this.cache.restrict(this.owner.getUniqueId());
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(previous, this.discord, version));
    this.cache.admit(this.owner, false, true, version);
    when(this.clock.instant()).thenReturn(LOGGED_IN.plusSeconds(299));
    final var token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    when(this.clock.instant()).thenReturn(LOGGED_IN.plusSeconds(300));
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.reserve(token, this.discord, version));
  }

  @Test
  void competing_claims_have_one_winner_and_a_closed_cache_revokes_the_winning_request() throws Exception {
    final var token = this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID).orElseThrow();
    final var start = new CountDownLatch(1);
    final Callable<Boolean> claim = () -> {
      assertThat(start.await(3, TimeUnit.SECONDS)).isTrue();
      try {
        this.cache.reserve(token, this.telegram);
        return true;
      } catch (IllegalArgumentException stale) {
        return false;
      }
    };
    final var executor = Executors.newFixedThreadPool(2);
    try {
      final var first = executor.submit(claim);
      final var second = executor.submit(claim);
      start.countDown();
      assertThat(List.of(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
      this.cache.close();
      assertThat(this.cache.admitted(this.owner)).isFalse();
      assertThat(this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID)).isEmpty();
    } finally {
      executor.shutdownNow();
      assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void web_invitation_is_bound_to_its_account_and_preview_does_not_consume_it() {
    final var old = this.cache.offerWeb("fixture", this.discord).orElseThrow();
    final var token = this.cache.offerWeb("fixture", this.discord).orElseThrow();
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.web("fixture", old, false));
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.web("other", token, true));
    assertThat(this.cache.web("fixture", token, false)).isEqualTo(this.discord);
    assertThat(this.cache.web("fixture", token, true)).isEqualTo(this.discord);
    assertThatIllegalArgumentException().isThrownBy(() -> this.cache.web("fixture", token, true));
  }

  private static Player player(final UUID id) {
    final var player = mock(Player.class);
    when(player.getUniqueId()).thenReturn(id);
    when(player.getUsername()).thenReturn("Fixture");
    when(player.isActive()).thenReturn(true);
    return player;
  }
}
