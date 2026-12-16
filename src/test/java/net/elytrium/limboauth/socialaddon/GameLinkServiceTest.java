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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.velocitypowered.api.proxy.Player;
import java.time.Clock;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.socialaddon.social.AbstractSocial.ButtonItem;
import net.elytrium.limboauth.socialaddon.social.AbstractSocial.ButtonVisibility;
import net.elytrium.limboauth.socialaddon.social.DiscordSocial;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class GameLinkServiceTest {

  private final Player owner = mock(Player.class);
  private final SocialLinkCache cache = new SocialLinkCacheImplementation(Clock.systemUTC());
  private final SocialManager messages = mock(SocialManager.class);
  private final DiscordSocial discord = mock(DiscordSocial.class);
  private final GameLinkService.Commit commit = mock(GameLinkService.Commit.class);
  private final AtomicReference<String> approval = new AtomicReference<>();
  private final CompletableFuture<Boolean> delivery = new CompletableFuture<>();
  private final GameLinkService service = new GameLinkService(this.cache, "https://islandia.test/account/", "addsocial",
      this.messages, Runnable::run, this.commit, token -> {
        this.approval.set(token);
        return this.delivery;
      });

  @BeforeEach
  void prepare() {
    when(this.owner.getUsername()).thenReturn("Fixture");
    when(this.owner.getUniqueId()).thenReturn(UUID.randomUUID());
    when(this.owner.isActive()).thenReturn(true);
    when(this.messages.discord()).thenReturn(this.discord);
    this.cache.admit(this.owner, true, true, OptionalLong.empty());
  }

  @Test
  void links_bind_only_to_provider_hosts_and_discord_requires_a_registered_callback() {
    assertThat(this.service.issue(this.owner, DatabaseField.TELEGRAM_ID, "https://t.me/bot")).get()
        .asString().matches("https://t.me/bot[?]start=[A-Za-z0-9_-]{43}");
    assertThat(this.service.issue(this.owner, DatabaseField.VK_ID, "https://vk.me/club42")).get()
        .asString().matches("https://vk.me/club42[?]ref=[A-Za-z0-9_-]{43}");
    assertThat(this.service.issue(this.owner, DatabaseField.VK_ID, "https://vk.me.attacker.test/club1")).isEmpty();
    assertThat(this.service.issue(this.owner, DatabaseField.TELEGRAM_ID, "https://t.me/bot?start=other")).isEmpty();
    assertThat(this.service.issue(this.owner, DatabaseField.DISCORD_ID, "https://discord.com/users/7")).isEmpty();
    when(this.discord.oauthClient()).thenReturn(Optional.of("7"));
    assertThat(this.service.issue(this.owner, DatabaseField.DISCORD_ID, "https://discord.com/users/7")).get()
        .asString().matches("https://islandia.test/account/#discord=[A-Za-z0-9_-]{43}");
  }

  @Test
  @SuppressWarnings("unchecked")
  void bot_prompts_show_the_requested_player_and_final_game_consent_is_single_use() throws Exception {
    final String token = this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID).orElseThrow();
    this.service.startBot(DatabaseField.TELEGRAM_ID, 87L, "account", token);
    final ArgumentCaptor<List<List<ButtonItem>>> buttons = ArgumentCaptor.forClass(List.class);
    verify(this.messages).broadcastMessage(eq("TELEGRAM_ID"), eq(87L), contains("Fixture"), buttons.capture(), eq(ButtonVisibility.PREFER_INLINE));
    final String decision = buttons.getValue().get(0).get(0).getId();
    assertThat(decision.length()).isLessThanOrEqualTo(64);
    assertThat(this.service.decideBot("TELEGRAM_ID", 87L, decision)).isTrue();
    verify(this.commit, never()).bind(any());
    final var prompt = ArgumentCaptor.forClass(Component.class);
    verify(this.owner).sendMessage(prompt.capture());
    final var confirm = prompt.getValue().children().stream().map(Component::clickEvent).filter(Objects::nonNull).findFirst().orElseThrow();
    final String command = confirm.value();
    assertThat(command).startsWith("/addsocial accept ").doesNotContain(token);
    this.service.decideGame(this.owner, command.split(" ")[2], true);
    this.service.decideGame(this.owner, command.split(" ")[2], true);
    final var request = ArgumentCaptor.forClass(SocialLinkCache.Request.class);
    verify(this.commit).bind(request.capture());
    assertThat(request.getValue().session().player()).isSameAs(this.owner);
    assertThat(request.getValue().contact().display()).isEqualTo("Telegram @account (ID 87)");
    assertThat(this.approval.get()).isNull();
  }

  @Test
  void trusted_telegram_consent_requires_an_independent_approval_before_the_game_prompt() throws Exception {
    final String token = this.consentFromTrustedLogin();
    assertThat(this.cache.previewApproval(token).contact().account()).isEqualTo("@account (ID 87)");
    this.delivery.complete(true);
    verify(this.messages).broadcastMessage(eq("TELEGRAM_ID"), eq(87L), contains("почту"));
    verify(this.messages, never()).broadcastMessage(eq("TELEGRAM_ID"), eq(87L), contains(token));
    assertThatIllegalArgumentException().isThrownBy(() -> this.service.approveBot(token, 6));
    verify(this.owner, never()).sendMessage(any(Component.class));
    assertThat(this.service.approveBot(token, 7)).isEqualTo("Fixture");
    assertThatIllegalArgumentException().isThrownBy(() -> this.service.approveBot(token, 7));
    final var prompt = ArgumentCaptor.forClass(Component.class);
    verify(this.owner).sendMessage(prompt.capture());
    verify(this.commit, never()).bind(any());
    final var confirm = prompt.getValue().children().stream().map(Component::clickEvent).filter(Objects::nonNull).findFirst().orElseThrow();
    assertThat(confirm.value()).doesNotContain(token);
    this.service.decideGame(this.owner, confirm.value().split(" ")[2], true);
    verify(this.commit).bind(any());
  }

  @Test
  void failed_delivery_cancels_the_pending_approval() {
    final var token = this.consentFromTrustedLogin();
    this.delivery.completeExceptionally(new IllegalStateException("Delivery unavailable"));
    assertThatIllegalArgumentException().isThrownBy(() -> this.service.approveBot(token, 7));
    verify(this.owner, never()).sendMessage(any(Component.class));
    verify(this.messages).broadcastMessage(eq("TELEGRAM_ID"), eq(87L), contains("/addsocial"));
  }

  @Test
  void late_delivery_does_not_cancel_a_reissued_invitation() {
    final String token = this.consentFromTrustedLogin();
    final String replacement = this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID).orElseThrow();
    this.delivery.complete(false);
    assertThatIllegalArgumentException().isThrownBy(() -> this.service.approveBot(token, 7));
    assertThat(this.cache.reserve(replacement, new SocialLinkCache.Contact(DatabaseField.TELEGRAM_ID, 87L, "account"))).isNotNull();
    verify(this.messages, never()).broadcastMessage(eq("TELEGRAM_ID"), eq(87L), any(String.class));
  }

  private String consentFromTrustedLogin() {
    this.cache.admit(this.owner, false, true, OptionalLong.of(7L));
    final var token = this.cache.issue(this.owner, DatabaseField.TELEGRAM_ID).orElseThrow();
    final var pending = this.cache.reserve(token, new SocialLinkCache.Contact(DatabaseField.TELEGRAM_ID, 87L, "account"));
    assertThat(this.service.decideBot("TELEGRAM_ID", 87L, "link_yes:" + pending.token())).isTrue();
    assertThat(this.approval.get()).isNotNull().isNotIn(token, pending.token());
    return this.approval.get();
  }

  @Test
  void delayed_commit_cannot_attach_after_the_original_player_leaves() throws Exception {
    final var queued = new ArrayDeque<Runnable>();
    final var delayed = new GameLinkService(this.cache, "https://islandia.test/account/", "addsocial", this.messages, queued::add,
        this.commit, ignored -> this.delivery);
    final String token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    final var request = this.cache.reserve(token, new SocialLinkCache.Contact(DatabaseField.DISCORD_ID, 32L, "user"));
    delayed.decideGame(this.owner, request.token(), true);
    this.cache.disconnect(this.owner);
    queued.remove().run();
    verify(this.commit, never()).bind(any());
  }

  @Test
  void game_prompt_has_bold_accept_and_decline_buttons() {
    final String token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    this.service.discord(token, "42", "account.name", OptionalLong.empty());
    final var prompt = ArgumentCaptor.forClass(Component.class);
    verify(this.owner).sendMessage(prompt.capture());
    final var buttons = prompt.getValue().children().stream().filter(part -> part.clickEvent() != null).toList();
    assertThat(buttons).extracting(Component::color).containsExactly(NamedTextColor.GREEN, NamedTextColor.RED);
    assertThat(buttons).allSatisfy(button -> {
      assertThat(button.decoration(TextDecoration.BOLD)).isEqualTo(TextDecoration.State.TRUE);
      assertThat(Objects.requireNonNull(button.clickEvent()).action()).isEqualTo(ClickEvent.Action.RUN_COMMAND);
    });
    assertThat(Objects.requireNonNull(buttons.get(0).clickEvent()).value()).startsWith("/addsocial accept ");
    assertThat(Objects.requireNonNull(buttons.get(1).clickEvent()).value()).startsWith("/addsocial decline ");
  }

  @Test
  void discord_rejects_control_characters_and_does_not_persist_on_oauth_return() throws Exception {
    final String token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    assertThatIllegalArgumentException().isThrownBy(() -> this.service.discord(token, "42", "invalid\ntext", OptionalLong.empty()));
    assertThat(this.service.discord(token, "42", "account.name", OptionalLong.empty())).isEqualTo("Fixture");
    verify(this.owner).sendMessage(any(Component.class));
    verify(this.commit, never()).bind(any());
    assertThatIllegalArgumentException().isThrownBy(() -> this.service.discord(token, "99", "other", OptionalLong.empty()));
  }
}
