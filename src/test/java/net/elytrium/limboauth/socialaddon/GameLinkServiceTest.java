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
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.socialaddon.social.AbstractSocial.ButtonItem;
import net.elytrium.limboauth.socialaddon.social.AbstractSocial.ButtonVisibility;
import net.elytrium.limboauth.socialaddon.social.DiscordSocial;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class GameLinkServiceTest {

  private final Player owner = mock(Player.class);
  private final SocialLinkCache cache = new SocialLinkCacheImplementation(Clock.systemUTC());
  private final SocialManager messages = mock(SocialManager.class);
  private final DiscordSocial discord = mock(DiscordSocial.class);
  private final GameLinkService.Commit commit = mock(GameLinkService.Commit.class);
  private final GameLinkService service = new GameLinkService(this.cache, "https://islandia.test/account/", "addsocial",
      this.messages, Runnable::run, this.commit);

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
  }

  @Test
  void delayed_commit_cannot_attach_after_the_original_player_leaves() throws Exception {
    final var queued = new ArrayDeque<Runnable>();
    final var delayed = new GameLinkService(this.cache, "https://islandia.test/account/", "addsocial", this.messages, queued::add, this.commit);
    final String token = this.cache.issue(this.owner, DatabaseField.DISCORD_ID).orElseThrow();
    final var request = this.cache.reserve(token, new SocialLinkCache.Contact(DatabaseField.DISCORD_ID, 32L, "user"));
    delayed.decideGame(this.owner, request.token(), true);
    this.cache.disconnect(this.owner);
    queued.remove().run();
    verify(this.commit, never()).bind(any());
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
