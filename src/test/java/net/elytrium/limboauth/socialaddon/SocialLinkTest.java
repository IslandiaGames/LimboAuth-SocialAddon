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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.PlayerChannelRegisterEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.elytrium.commons.kyori.serialization.Serializer;
import net.elytrium.commons.kyori.serialization.Serializers;
import net.elytrium.limboauth.socialaddon.command.ValidateLinkCommand;
import net.elytrium.limboauth.socialaddon.listener.SocialLinkListener;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.ComponentIteratorType;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;

class SocialLinkTest {

  @TempDir
  Path directory;

  @Test
  void service_aliases_open_their_configured_bot_without_confirming_an_account() throws Exception {
    Settings settings = this.settings();
    SocialLinkMenu menu = this.menu(settings);
    Player player = player();
    Addon addon = mock(Addon.class);
    ValidateLinkCommand command = new ValidateLinkCommand(addon, menu);
    for (String alias : List.of("addtg", "addds", "addvk", "addsocial")) {
      SimpleCommand.Invocation invocation = mock(SimpleCommand.Invocation.class);
      when(invocation.source()).thenReturn(player);
      when(invocation.alias()).thenReturn(alias);
      when(invocation.arguments()).thenReturn(new String[0]);
      command.execute(invocation);
    }
    ArgumentCaptor<Component> messages = ArgumentCaptor.forClass(Component.class);
    verify(player, times(4)).sendMessage(messages.capture());
    List<Component> values = messages.getAllValues();
    assertThat(urls(values.get(0))).containsExactly(settings.MAIN.TELEGRAM.CONTACT);
    assertThat(urls(values.get(1))).containsExactly(settings.MAIN.DISCORD.CONTACT);
    assertThat(urls(values.get(2))).containsExactly("https://vk.me/test_bot");
    assertThat(urls(values.get(3))).hasSize(3);
    verify(addon, never()).linkSocial(any(), any(), any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void repeated_commands_replace_the_greeting_and_offer_only_personal_links_for_unbound_services() throws Exception {
    final var settings = this.settings();
    final var player = player();
    final var links = mock(GameLinkService.class);
    when(links.admitted(player)).thenReturn(true);
    final String telegram = settings.MAIN.TELEGRAM.CONTACT + "?start=invitation";
    when(links.issue(player, DatabaseField.TELEGRAM_ID, settings.MAIN.TELEGRAM.CONTACT)).thenReturn(Optional.of(telegram));
    final var social = mock(SocialPlayer.class);
    when(social.getDiscordID()).thenReturn(42L);
    when(social.getTelegramID()).thenReturn(null);
    when(social.getVkID()).thenReturn(null);
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    when(dao.queryForId("fixture")).thenReturn(social);
    final var queued = new ArrayDeque<Runnable>();
    final var listener = new SocialLinkListener(dao, this.menu(settings, Optional.of(links)), mock(Logger.class), System::nanoTime, queued::add);
    listener.onServerConnected(new ServerPostConnectEvent(player, null));
    final var addon = mock(Addon.class);
    when(addon.identity()).thenReturn(mock(GameIdentity.class));
    final var command = new ValidateLinkCommand(addon, listener::request);
    final var invocation = mock(SimpleCommand.Invocation.class);
    when(invocation.source()).thenReturn(player);
    when(invocation.arguments()).thenReturn(new String[0]);
    when(invocation.alias()).thenReturn("addds", "addsocial");
    command.execute(invocation);
    command.execute(invocation);
    verify(dao, never()).queryForId(any());
    verify(player, never()).sendMessage(any(Component.class));
    assertThat(queued).hasSize(1);
    queued.remove().run();
    verify(player).sendMessage(any(Component.class));
    listener.retryPending();
    listener.retryPending();
    final var message = ArgumentCaptor.forClass(Component.class);
    verify(player).sendMessage(message.capture());
    verify(dao).queryForId("fixture");
    verify(links, never()).issue(player, DatabaseField.DISCORD_ID, settings.MAIN.DISCORD.CONTACT);
    assertThat(urls(message.getValue())).containsExactly(telegram);
    assertThat(text(message.getValue())).contains("[Telegram]", "[Discord ✓]", "[VK] ×").doesNotContain("Войти с паролем", "reauth");
    assertThat(hints(message.getValue())).contains("5 мин.", "/addsocial", "уже привязан", "временно недоступен").doesNotContain("!account link");
  }

  @Test
  @SuppressWarnings("unchecked")
  void command_before_admission_does_not_reveal_the_players_links() throws Exception {
    final var links = mock(GameLinkService.class);
    final var player = player();
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var listener = new SocialLinkListener(dao, this.menu(this.settings(), Optional.of(links)), mock(Logger.class), System::nanoTime, Runnable::run);
    listener.request(player, "addsocial");
    listener.retryPending();
    verify(dao, never()).queryForId(any());
    verify(links, never()).issue(any(), any(), any());
    final var message = ArgumentCaptor.forClass(Component.class);
    verify(player).sendMessage(message.capture());
    assertThat(text(message.getValue())).contains("Завершите вход");
  }

  @Test
  void greeting_after_auto_login_only_requests_help_for_unlinked_services() throws Exception {
    final var links = mock(GameLinkService.class);
    final var player = player();
    when(links.requiresLogin(player)).thenReturn(true);
    final var settings = this.settings();
    settings.MAIN.LINKAGE_MAIN_CMD = "connect";
    final var menu = this.menu(settings, Optional.of(links));
    final var greeting = menu.announcement(player, Set.of(DatabaseField.DISCORD_ID)).orElseThrow();
    assertThat(text(greeting)).contains("[Telegram]", "[Discord ✓]", "[VK]").doesNotContain("Войти с паролем", "reauth");
    assertThat(hints(greeting)).contains("Как привязать сервис").doesNotContain("reauth", "войдите с паролем");
    assertThat(clicks(greeting)).containsExactly(ClickEvent.runCommand("/connect"), ClickEvent.runCommand("/connect"));
    verify(links, never()).issue(any(), any(), any());
  }

  @Test
  void restricted_linking_shows_one_plain_hint_instead_of_another_menu_or_a_reset_button() throws Exception {
    final var links = mock(GameLinkService.class);
    final var player = player();
    when(links.requiresLogin(player)).thenReturn(true);
    final var menu = this.menu(this.settings(), Optional.of(links));
    for (final String alias : List.of("addsocial", "2fa", "addtg", "addds", "addvk")) {
      final var message = menu.usage(player, alias);
      assertThat(text(message)).containsOnlyOnce("/addsocial reauth")
          .doesNotContain("Войти с паролем", "[Telegram", "[Discord", "[VK", "{COMMAND}");
      assertThat(clicks(message)).isEmpty();
      assertThat(hints(message)).isEmpty();
    }
    verify(links, never()).issue(any(), any(), any());
  }

  @Test
  void only_unlinked_providers_need_the_configured_reauthentication_hint() throws Exception {
    final var links = mock(GameLinkService.class);
    final var player = player();
    when(links.requiresLogin(player)).thenReturn(true);
    final var settings = this.settings();
    settings.MAIN.LINKAGE_MAIN_CMD = "connect";
    settings.MAIN.STRINGS.LINK_REAUTH_HINT = "&7Сбросьте автовход командой &f{COMMAND} reauth&7.";
    final var menu = this.menu(settings, Optional.of(links));
    final var linked = menu.usage(player, "connect", Set.of(DatabaseField.values()));
    assertThat(text(linked)).contains("[Telegram ✓]", "[VK ✓]", "[Discord ✓]").doesNotContain("Войти с паролем", "reauth");
    assertThat(clicks(linked)).isEmpty();
    final var discord = Set.of(DatabaseField.DISCORD_ID);
    assertThat(text(menu.usage(player, "addds", discord))).contains("[Discord ✓]").doesNotContain("reauth");
    assertThat(text(menu.usage(player, "addtg", discord))).isEqualTo("Сбросьте автовход командой /connect reauth.");
    verify(links, never()).issue(any(), any(), any());
  }

  @Test
  void manually_entered_reauth_still_requests_a_password_login() throws Exception {
    final var player = player();
    final var menu = this.menu(this.settings());
    final var addon = mock(Addon.class);
    final var identity = mock(GameIdentity.class);
    when(addon.identity()).thenReturn(identity);
    final var invocation = mock(SimpleCommand.Invocation.class);
    when(invocation.source()).thenReturn(player);
    when(invocation.arguments()).thenReturn(new String[]{"reauth"});
    new ValidateLinkCommand(addon, menu).execute(invocation);
    verify(identity).resetAutoLogin(player);
  }

  @Test
  @SuppressWarnings("unchecked")
  void command_during_an_announcement_lookup_prevents_the_stale_result_from_issuing_links() throws Exception {
    final var links = mock(GameLinkService.class);
    final var player = player();
    when(links.admitted(player)).thenReturn(true);
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var listener = new SocialLinkListener(dao, this.menu(this.settings(), Optional.of(links)), mock(Logger.class), System::nanoTime, Runnable::run);
    when(dao.queryForId("fixture")).thenAnswer(ignored -> {
      listener.request(player, "addvk");
      return null;
    }).thenReturn(null);
    listener.onServerConnected(new ServerPostConnectEvent(player, null));
    listener.retryPending();
    listener.retryPending();
    final var message = ArgumentCaptor.forClass(Component.class);
    verify(player).sendMessage(message.capture());
    assertThat(text(message.getValue())).contains("[VK]").doesNotContain("Telegram", "Discord");
    verify(links).issue(player, DatabaseField.VK_ID, "https://vk.me/test_bot");
    verify(dao).queryForId("fixture");
  }

  @Test
  @SuppressWarnings("unchecked")
  void repeated_commands_reissue_links_but_only_read_status_once_per_minute() throws Exception {
    final var settings = this.settings();
    final var player = player();
    final var links = mock(GameLinkService.class);
    when(links.admitted(player)).thenReturn(true);
    final String contact = settings.MAIN.TELEGRAM.CONTACT;
    when(links.issue(player, DatabaseField.TELEGRAM_ID, contact))
        .thenReturn(Optional.of(contact + "?start=first")).thenReturn(Optional.of(contact + "?start=second"));
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var social = mock(SocialPlayer.class);
    when(social.getTelegramID()).thenReturn(12L);
    when(dao.queryForId("fixture")).thenReturn(null).thenReturn(social);
    final var clock = new AtomicLong();
    final var queued = new ArrayDeque<Runnable>();
    final var listener = new SocialLinkListener(dao, this.menu(settings, Optional.of(links)), mock(Logger.class), clock::get, queued::add);
    listener.onServerConnected(new ServerPostConnectEvent(player, null));
    listener.retryPending();
    clock.set(TimeUnit.SECONDS.toNanos(59));
    listener.request(player, "addsocial");
    verify(dao).queryForId("fixture");
    assertThat(queued).isEmpty();
    clock.set(TimeUnit.MINUTES.toNanos(1));
    listener.request(player, "addtg");
    queued.remove().run();
    verify(dao, times(2)).queryForId("fixture");
    final var messages = ArgumentCaptor.forClass(Component.class);
    verify(player, times(3)).sendMessage(messages.capture());
    final var values = messages.getAllValues();
    assertThat(urls(values.get(0))).containsExactly(contact + "?start=first");
    assertThat(urls(values.get(1))).containsExactly(contact + "?start=second");
    assertThat(text(values.get(2))).contains("[Telegram ✓]");
    assertThat(urls(values.get(2))).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void changes_during_and_after_lookup_refresh_checkmarks_without_reusing_stale_results() throws Exception {
    final var player = player();
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var linked = mock(SocialPlayer.class);
    when(linked.getDiscordID()).thenReturn(42L);
    final var queued = new ArrayDeque<Runnable>();
    final var listener = new SocialLinkListener(dao, this.menu(this.settings()), mock(Logger.class), () -> 0L, queued::add);
    when(dao.queryForId("fixture")).thenAnswer(ignored -> {
      listener.invalidate(player);
      return null;
    }).thenReturn(linked).thenReturn(null);
    listener.request(player, "addsocial");
    queued.remove().run();
    verify(player, never()).sendMessage(any(Component.class));
    queued.remove().run();
    listener.invalidate(player);
    listener.request(player, "addsocial");
    queued.remove().run();
    final var messages = ArgumentCaptor.forClass(Component.class);
    verify(player, times(2)).sendMessage(messages.capture());
    assertThat(text(messages.getAllValues().get(0))).contains("[Discord ✓]");
    assertThat(text(messages.getAllValues().get(1))).contains("[Discord]");
    verify(dao, times(3)).queryForId("fixture");
    assertThat(queued).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void commands_retry_a_failed_read_and_cancel_scheduled_work_on_disconnect_or_reload() throws Exception {
    final var player = player();
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var queued = new ArrayDeque<Runnable>();
    final var listener = new SocialLinkListener(dao, this.menu(this.settings()), mock(Logger.class), () -> 0L, queued::add);
    when(dao.queryForId("fixture")).thenThrow(new SQLException("Unavailable")).thenReturn(null);
    listener.request(player, "addsocial");
    queued.remove().run();
    listener.request(player, "addsocial");
    queued.remove().run();
    final var disconnect = mock(DisconnectEvent.class);
    when(disconnect.getPlayer()).thenReturn(player);
    listener.invalidate(player);
    listener.request(player, "addsocial");
    listener.onDisconnect(disconnect);
    listener.request(player, "addsocial");
    queued.remove().run();
    listener.stop();
    queued.remove().run();
    final var messages = ArgumentCaptor.forClass(Component.class);
    verify(player, times(2)).sendMessage(messages.capture());
    assertThat(text(messages.getAllValues().get(0))).contains("Не удалось проверить привязки");
    assertThat(urls(messages.getAllValues().get(1))).hasSize(3);
    verify(dao, times(2)).queryForId("fixture");
    assertThat(queued).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void rejected_and_failed_lookups_release_the_connection_without_automatic_retries() throws Exception {
    final var player = player();
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var queued = new ArrayDeque<Runnable>();
    final var submitted = new AtomicInteger();
    final var listener = new SocialLinkListener(dao, this.menu(this.settings()), mock(Logger.class), () -> 0L, task -> {
      if (submitted.getAndIncrement() == 0) {
        throw new RejectedExecutionException();
      }
      queued.add(task);
    });
    when(dao.queryForId("fixture")).thenThrow(new IllegalStateException("Closed")).thenReturn(null);
    listener.request(player, "addsocial");
    verify(dao, never()).queryForId(any());
    listener.request(player, "addsocial");
    queued.remove().run();
    assertThat(queued).isEmpty();
    listener.request(player, "addsocial");
    queued.remove().run();
    final var messages = ArgumentCaptor.forClass(Component.class);
    verify(player, times(3)).sendMessage(messages.capture());
    assertThat(text(messages.getAllValues().get(0))).contains("Повторите команду позже");
    assertThat(text(messages.getAllValues().get(1))).contains("Повторите команду позже");
    assertThat(urls(messages.getAllValues().get(2))).hasSize(3);
    verify(dao, times(2)).queryForId("fixture");
  }

  @Test
  @SuppressWarnings("unchecked")
  void command_burst_during_a_slow_query_uses_one_worker_and_sends_only_the_last_menu() throws Exception {
    final var player = player();
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var entered = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    when(dao.queryForId("fixture")).thenAnswer(ignored -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return null;
    });
    final var menu = this.menu(this.settings());
    final var executor = Executors.newFixedThreadPool(2);
    final var submitted = new AtomicInteger();
    final var listener = new SocialLinkListener(dao, menu, mock(Logger.class), System::nanoTime, task -> {
      submitted.incrementAndGet();
      executor.execute(task);
    });
    try {
      listener.request(player, "addsocial");
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      for (int call = 0; call < 100; call++) {
        listener.request(player, "addsocial");
      }
      listener.request(player, "addvk");
      verify(player, never()).sendMessage(any(Component.class));
      release.countDown();
      executor.shutdown();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
      assertThat(submitted.get()).isEqualTo(1);
      verify(dao).queryForId("fixture");
      final var message = ArgumentCaptor.forClass(Component.class);
      verify(player).sendMessage(message.capture());
      assertThat(urls(message.getValue())).containsExactly("https://vk.me/test_bot");
    } finally {
      release.countDown();
      listener.stop();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void disabled_or_invalid_contacts_never_produce_links_on_modern_or_legacy_clients() throws Exception {
    Settings settings = this.settings();
    settings.MAIN.TELEGRAM.ENABLED = false;
    settings.MAIN.DISCORD.CONTACT = "javascript:alert(1)";
    SocialLinkMenu menu = this.menu(settings);
    Player player = player();
    for (ProtocolVersion version : List.of(ProtocolVersion.MINECRAFT_1_8, ProtocolVersion.MINECRAFT_1_16)) {
      when(player.getProtocolVersion()).thenReturn(version);
      assertThat(urls(menu.announcement(player).orElseThrow())).containsExactly("https://vk.me/test_bot");
      assertThat(urls(menu.usage(player, "addtg"))).isEmpty();
      assertThat(urls(menu.usage(player, "addds"))).isEmpty();
    }
    settings.MAIN.VK.CONTACT = "https://secret@example.invalid/";
    assertThat(this.menu(settings).announcement(player)).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void invitation_follows_first_successful_connection_and_allows_a_new_login_after_disconnect() throws Exception {
    Settings settings = this.settings();
    Dao<SocialPlayer, String> dao = mock(Dao.class);
    SocialLinkListener listener = new SocialLinkListener(dao, this.menu(settings), mock(Logger.class), System::nanoTime, Runnable::run);
    Player player = player();
    ServerPostConnectEvent connected = new ServerPostConnectEvent(player, null);
    listener.onServerConnected(connected);
    listener.onServerConnected(connected);
    listener.onServerConnected(new ServerPostConnectEvent(player, mock(RegisteredServer.class)));
    verify(dao, never()).queryForId(any());
    listener.retryPending();
    listener.retryPending();
    verify(player).sendMessage(any(Component.class));
    verify(dao).queryForId("fixture");
    DisconnectEvent disconnect = mock(DisconnectEvent.class);
    when(disconnect.getPlayer()).thenReturn(player);
    listener.onDisconnect(disconnect);
    listener.onServerConnected(connected);
    listener.retryPending();
    verify(player, times(2)).sendMessage(any(Component.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void client_invitation_follows_linked_buttons_once_per_connection_and_only_the_domain_is_clickable() throws Exception {
    final var settings = this.settings();
    Settings.IMP.MAIN = settings.MAIN;
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var social = new SocialPlayer("fixture");
    social.setDiscordID(12L);
    social.setTelegramID(34L);
    social.setVkID(56L);
    when(dao.queryForId("fixture")).thenReturn(social);
    final var clock = new AtomicLong();
    final var listener = new SocialLinkListener(dao, this.menu(settings), mock(Logger.class), clock::get, Runnable::run);
    final var player = player();
    listener.onServerConnected(new ServerPostConnectEvent(player, null));
    listener.retryPending();
    verify(player).sendMessage(any(Component.class));
    clock.addAndGet(TimeUnit.SECONDS.toNanos(4));
    listener.retryPending();
    listener.onServerConnected(new ServerPostConnectEvent(player, mock(RegisteredServer.class)));
    listener.retryPending();
    final var messages = ArgumentCaptor.forClass(Component.class);
    verify(player, times(2)).sendMessage(messages.capture());
    assertThat(text(messages.getAllValues().get(0))).contains("[Telegram ✓]", "[Discord ✓]", "[VK ✓]");
    final var invitation = messages.getValue();
    assertThat(text(invitation)).isEqualTo("Mellow Client — наш клиент для комфортной игры на Islandia\nСкачать » mellow-client.ru");
    assertThat(color(invitation, "Mellow Client")).contains(NamedTextColor.LIGHT_PURPLE);
    assertThat(invitation.children().get(0).decoration(TextDecoration.BOLD)).isEqualTo(TextDecoration.State.TRUE);
    assertThat(color(invitation, "mellow-client.ru")).contains(NamedTextColor.AQUA);
    assertThat(clicks(invitation)).containsExactly(ClickEvent.openUrl("https://mellow-client.ru/"));
    assertThat(invitation.children().get(invitation.children().size() - 1).clickEvent()).isEqualTo(ClickEvent.openUrl("https://mellow-client.ru/"));
    listener.request(player, "addsocial");
    listener.retryPending();
    verify(player, times(3)).sendMessage(any(Component.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void channel_registration_before_or_after_connection_suppresses_only_that_connections_offer() throws Exception {
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var clock = new AtomicLong();
    final var listener = new SocialLinkListener(dao, this.menu(this.settings()), mock(Logger.class), clock::get, Runnable::run);
    final var channel = MinecraftChannelIdentifier.from("mellow:islandia");
    final var before = player();
    listener.onChannelRegister(new PlayerChannelRegisterEvent(before, List.of(channel)));
    listener.onServerConnected(new ServerPostConnectEvent(before, null));
    final var after = player();
    listener.onServerConnected(new ServerPostConnectEvent(after, null));
    listener.retryPending();
    clock.addAndGet(TimeUnit.SECONDS.toNanos(2));
    listener.onChannelRegister(new PlayerChannelRegisterEvent(after, List.of(channel)));
    clock.addAndGet(TimeUnit.SECONDS.toNanos(2));
    listener.retryPending();
    verify(before).sendMessage(any(Component.class));
    verify(after).sendMessage(any(Component.class));
    final var disconnect = mock(DisconnectEvent.class);
    when(disconnect.getPlayer()).thenReturn(after);
    listener.onDisconnect(disconnect);
    listener.onServerConnected(new ServerPostConnectEvent(after, null));
    listener.onChannelRegister(new PlayerChannelRegisterEvent(after, List.of(MinecraftChannelIdentifier.from("example:client"))));
    clock.addAndGet(TimeUnit.SECONDS.toNanos(4));
    listener.retryPending();
    verify(after, times(3)).sendMessage(any(Component.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void client_invitation_waits_for_the_social_lookup_even_after_registration_grace() throws Exception {
    final Dao<SocialPlayer, String> dao = mock(Dao.class);
    final var clock = new AtomicLong();
    final var listener = new SocialLinkListener(dao, this.menu(this.settings()), mock(Logger.class), clock::get, Runnable::run);
    final var player = player();
    when(dao.queryForId("fixture")).thenAnswer(invocation -> {
      clock.addAndGet(TimeUnit.SECONDS.toNanos(10));
      listener.retryPending();
      verify(player, never()).sendMessage(any(Component.class));
      return null;
    });
    listener.onServerConnected(new ServerPostConnectEvent(player, null));
    listener.retryPending();
    final var messages = ArgumentCaptor.forClass(Component.class);
    verify(player, times(2)).sendMessage(messages.capture());
    assertThat(text(messages.getAllValues().get(0))).contains("[Telegram]");
    assertThat(text(messages.getValue())).startsWith("Mellow Client");
  }

  @Test
  @SuppressWarnings("unchecked")
  void connection_event_returns_without_waiting_for_the_invitation_database() throws Exception {
    Settings settings = this.settings();
    Dao<SocialPlayer, String> dao = mock(Dao.class);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    when(dao.queryForId("fixture")).thenAnswer(invocation -> {
      entered.countDown();
      assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
      return null;
    });
    SocialLinkListener listener = new SocialLinkListener(dao, this.menu(settings), mock(Logger.class), () -> 0L, Runnable::run);
    Player player = player();
    ServerPostConnectEvent connected = new ServerPostConnectEvent(player, null);
    ExecutorService executor = Executors.newFixedThreadPool(2);
    try {
      Future<?> connection = executor.submit(() -> listener.onServerConnected(connected));
      connection.get(2, TimeUnit.SECONDS);
      verify(dao, never()).queryForId(any());
      final Future<?> lookup = executor.submit(listener::retryPending);
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      executor.submit(() -> listener.onServerConnected(connected)).get(2, TimeUnit.SECONDS);
      listener.retryPending();
      verify(player, never()).sendMessage(any(Component.class));
      release.countDown();
      lookup.get(10, TimeUnit.SECONDS);
      listener.retryPending();
      verify(dao).queryForId("fixture");
      verify(player).sendMessage(any(Component.class));
    } finally {
      release.countDown();
      listener.stop();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void every_link_combination_is_invited_with_only_its_linked_services_marked() throws Exception {
    Settings settings = this.settings();
    Dao<SocialPlayer, String> dao = mock(Dao.class);
    Settings.IMP.MAIN = settings.MAIN;
    SocialLinkListener listener = new SocialLinkListener(dao, this.menu(settings), mock(Logger.class), System::nanoTime, Runnable::run);
    for (int links = 0; links < 8; ++links) {
      SocialPlayer social = new SocialPlayer("fixture");
      social.setTelegramID((links & 1) == 0 ? null : 12L);
      social.setDiscordID((links & 2) == 0 ? null : 34L);
      social.setVkID((links & 4) == 0 ? null : 56L);
      when(dao.queryForId("fixture")).thenReturn(social);
      for (ProtocolVersion version : List.of(ProtocolVersion.MINECRAFT_1_8, ProtocolVersion.MINECRAFT_1_16)) {
        Player player = player();
        when(player.getProtocolVersion()).thenReturn(version);
        listener.onServerConnected(new ServerPostConnectEvent(player, null));
        listener.retryPending();
        ArgumentCaptor<Component> message = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(message.capture());
        assertThat(text(message.getValue())).contains(
            "[Telegram" + ((links & 1) == 0 ? "" : " ✓") + "]",
            "[Discord" + ((links & 2) == 0 ? "" : " ✓") + "]",
            "[VK" + ((links & 4) == 0 ? "" : " ✓") + "]");
        assertThat(urls(message.getValue())).hasSize(3);
        assertThat(color(message.getValue(), "Telegram")).contains(NamedTextColor.AQUA);
        assertThat(color(message.getValue(), "Discord")).contains(NamedTextColor.BLUE);
        assertThat(color(message.getValue(), "VK")).contains(NamedTextColor.DARK_AQUA);
      }
    }
    Player disconnected = player();
    when(disconnected.isActive()).thenReturn(false);
    listener.onServerConnected(new ServerPostConnectEvent(disconnected, null));
    verify(disconnected, never()).sendMessage(any(Component.class));
  }

  @Test
  @SuppressWarnings("unchecked")
  void blank_contacts_are_discovered_after_login_and_invitation_is_sent_once() throws Exception {
    Settings settings = this.settings();
    settings.MAIN.TELEGRAM.CONTACT = "";
    settings.MAIN.DISCORD.CONTACT = "";
    settings.MAIN.VK.CONTACT = "";
    Map<String, String> contacts = new ConcurrentHashMap<>();
    Serializer serializer = new Serializer(Objects.requireNonNull(Serializers.LEGACY_AMPERSAND.getSerializer()));
    SocialLinkMenu menu = new SocialLinkMenu(settings.MAIN, serializer, mock(Logger.class),
        field -> Optional.ofNullable(contacts.get(field)));
    Dao<SocialPlayer, String> dao = mock(Dao.class);
    AtomicLong clock = new AtomicLong();
    SocialLinkListener listener = new SocialLinkListener(dao, menu, mock(Logger.class), clock::get, Runnable::run);
    Player player = player();
    listener.onServerConnected(new ServerPostConnectEvent(player, null));
    listener.retryPending();
    verify(player, never()).sendMessage(any(Component.class));
    verify(dao, never()).queryForId(any());
    assertThat(urls(menu.usage(player, "addtg"))).isEmpty();
    contacts.put(SocialPlayer.TELEGRAM_DB_FIELD, "https://t.me/discovered_bot");
    listener.retryPending();
    listener.retryPending();
    ArgumentCaptor<Component> announcement = ArgumentCaptor.forClass(Component.class);
    verify(player).sendMessage(announcement.capture());
    assertThat(urls(announcement.getValue())).containsExactly("https://t.me/discovered_bot");
    verify(dao).queryForId("fixture");
    contacts.put(SocialPlayer.DISCORD_DB_FIELD, "https://discord.com/users/987654321");
    contacts.put(SocialPlayer.VK_DB_FIELD, "https://vk.me/club123456");
    assertThat(urls(menu.usage(player, "addtg"))).containsExactly("https://t.me/discovered_bot");
    assertThat(urls(menu.usage(player, "addds"))).containsExactly("https://discord.com/users/987654321");
    assertThat(urls(menu.usage(player, "addvk"))).containsExactly("https://vk.me/club123456");
    listener.retryPending();
    verify(player).sendMessage(any(Component.class));
  }

  @Test
  void explicit_contacts_take_priority_and_disabled_services_are_not_discovered() throws Exception {
    Settings settings = this.settings();
    settings.MAIN.TELEGRAM.ENABLED = false;
    settings.MAIN.TELEGRAM.CONTACT = "";
    Serializer serializer = new Serializer(Objects.requireNonNull(Serializers.LEGACY_AMPERSAND.getSerializer()));
    SocialLinkMenu menu = new SocialLinkMenu(settings.MAIN, serializer, mock(Logger.class),
        ignored -> Optional.of("https://example.invalid/discovered"));
    assertThat(urls(menu.usage(player(), "addtg"))).isEmpty();
    assertThat(urls(menu.usage(player(), "addds"))).containsExactly(settings.MAIN.DISCORD.CONTACT);
    assertThat(urls(menu.usage(player(), "addvk"))).containsExactly("https://vk.me/test_bot");
  }

  @Test
  @SuppressWarnings("unchecked")
  void delayed_social_contacts_expire_but_only_a_live_session_can_receive_the_client_offer() throws Exception {
    for (String scenario : List.of("disconnect", "shutdown", "timeout")) {
      Settings settings = this.settings();
      Settings.IMP.MAIN = settings.MAIN;
      settings.MAIN.TELEGRAM.CONTACT = "";
      settings.MAIN.DISCORD.ENABLED = false;
      settings.MAIN.VK.ENABLED = false;
      Map<String, String> contacts = new ConcurrentHashMap<>();
      Serializer serializer = new Serializer(Objects.requireNonNull(Serializers.LEGACY_AMPERSAND.getSerializer()));
      SocialLinkMenu menu = new SocialLinkMenu(settings.MAIN, serializer, mock(Logger.class),
          field -> Optional.ofNullable(contacts.get(field)));
      Dao<SocialPlayer, String> dao = mock(Dao.class);
      AtomicLong clock = new AtomicLong();
      SocialLinkListener listener = new SocialLinkListener(dao, menu, mock(Logger.class), clock::get, Runnable::run);
      Player player = player();
      listener.onServerConnected(new ServerPostConnectEvent(player, null));
      switch (scenario) {
        case "disconnect": {
          DisconnectEvent event = mock(DisconnectEvent.class);
          when(event.getPlayer()).thenReturn(player);
          listener.onDisconnect(event);
          break;
        }
        case "shutdown":
          listener.stop();
          break;
        default:
          clock.set(TimeUnit.MINUTES.toNanos(2));
          break;
      }
      contacts.put(SocialPlayer.TELEGRAM_DB_FIELD, "https://t.me/discovered_bot");
      listener.retryPending();
      listener.retryPending();
      if ("timeout".equals(scenario)) {
        final var message = ArgumentCaptor.forClass(Component.class);
        verify(player).sendMessage(message.capture());
        assertThat(text(message.getValue())).startsWith("Mellow Client").doesNotContain("Telegram", "Discord", "VK");
      } else {
        verify(player, never()).sendMessage(any(Component.class));
      }
      listener.stop();
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void linking_while_waiting_for_a_contact_updates_the_pending_invitation() throws Exception {
    Settings settings = this.settings();
    Settings.IMP.MAIN = settings.MAIN;
    settings.MAIN.TELEGRAM.CONTACT = "";
    settings.MAIN.DISCORD.ENABLED = false;
    settings.MAIN.VK.ENABLED = false;
    Map<String, String> contacts = new ConcurrentHashMap<>();
    Serializer serializer = new Serializer(Objects.requireNonNull(Serializers.LEGACY_AMPERSAND.getSerializer()));
    SocialLinkMenu menu = new SocialLinkMenu(settings.MAIN, serializer, mock(Logger.class),
        field -> Optional.ofNullable(contacts.get(field)));
    Dao<SocialPlayer, String> dao = mock(Dao.class);
    SocialLinkListener listener = new SocialLinkListener(dao, menu, mock(Logger.class), () -> 0L, Runnable::run);
    Player player = player();
    listener.onServerConnected(new ServerPostConnectEvent(player, null));
    SocialPlayer linked = new SocialPlayer("fixture");
    linked.setTelegramID(123L);
    when(dao.queryForId("fixture")).thenReturn(linked);
    contacts.put(SocialPlayer.TELEGRAM_DB_FIELD, "https://t.me/discovered_bot");
    listener.retryPending();
    listener.retryPending();
    ArgumentCaptor<Component> announcement = ArgumentCaptor.forClass(Component.class);
    verify(player).sendMessage(announcement.capture());
    assertThat(text(announcement.getValue())).contains("[Telegram ✓]").doesNotContain("Discord", "VK");
    verify(dao).queryForId("fixture");
  }

  @Test
  @SuppressWarnings("unchecked")
  void late_account_lookup_cannot_send_a_second_invitation_after_reconnection() throws Exception {
    Settings settings = this.settings();
    Settings.IMP.MAIN = settings.MAIN;
    Dao<SocialPlayer, String> dao = mock(Dao.class);
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger queries = new AtomicInteger();
    SocialPlayer linked = new SocialPlayer("fixture");
    linked.setDiscordID(123L);
    when(dao.queryForId("fixture")).thenAnswer(invocation -> {
      if (queries.getAndIncrement() == 0) {
        entered.countDown();
        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
        return null;
      }
      return linked;
    });
    SocialLinkListener listener = new SocialLinkListener(dao, this.menu(settings), mock(Logger.class), () -> 0L, Runnable::run);
    Player player = player();
    ServerPostConnectEvent connected = new ServerPostConnectEvent(player, null);
    ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      listener.onServerConnected(connected);
      final Future<?> waiting = executor.submit(listener::retryPending);
      assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
      listener.retryPending();
      listener.onServerConnected(connected);
      verify(player, never()).sendMessage(any(Component.class));
      DisconnectEvent disconnect = mock(DisconnectEvent.class);
      when(disconnect.getPlayer()).thenReturn(player);
      listener.onDisconnect(disconnect);
      listener.onServerConnected(connected);
      listener.retryPending();
      release.countDown();
      waiting.get(10, TimeUnit.SECONDS);
      ArgumentCaptor<Component> announcement = ArgumentCaptor.forClass(Component.class);
      verify(player).sendMessage(announcement.capture());
      assertThat(text(announcement.getValue())).contains("[Discord ✓]");
      verify(dao, times(2)).queryForId("fixture");
    } finally {
      release.countDown();
      listener.stop();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private Settings settings() throws Exception {
    Path file = this.directory.resolve("config.yml");
    Files.writeString(file, """
        prefix: "&bIslandia &8>>&f"
        main:
          telegram:
            enabled: true
            contact: "https://t.me/islandia_test_bot"
            token: "test-only"
          discord:
            enabled: true
            contact: "https://discord.com/users/1234567890"
            token: "test-only"
          vk:
            enabled: true
            contact: "https://vk.ru/test_bot"
            token: "test-only"
          strings:
            link-announcement: "{PRFX} Link your account:"
        """);
    Settings settings = new Settings();
    settings.reload(file.toFile(), "Islandia");
    assertThat(settings.MAIN.TELEGRAM.ENABLED).isTrue();
    assertThat(settings.MAIN.DISCORD.ENABLED).isTrue();
    assertThat(settings.MAIN.VK.ENABLED).isTrue();
    return settings;
  }

  private SocialLinkMenu menu(Settings settings) {
    return this.menu(settings, Optional.empty());
  }

  private SocialLinkMenu menu(final Settings settings, final Optional<GameLinkService> links) {
    final var serializer = new Serializer(Objects.requireNonNull(Serializers.LEGACY_AMPERSAND.getSerializer()));
    return new SocialLinkMenu(settings.MAIN, serializer, mock(Logger.class), ignored -> Optional.empty(), links);
  }

  private static List<ClickEvent> clicks(final Component message) {
    final var clicks = new ArrayList<ClickEvent>();
    for (final var part : message.iterable(ComponentIteratorType.DEPTH_FIRST)) {
      final var click = part.clickEvent();
      if (click != null) {
        clicks.add(click);
      }
    }
    return clicks;
  }

  private static String hints(final Component message) {
    final var hints = new StringBuilder();
    for (final var part : message.iterable(ComponentIteratorType.DEPTH_FIRST)) {
      final var hover = part.hoverEvent();
      if (hover != null && hover.value() instanceof Component hint) {
        hints.append(text(hint));
      }
    }
    return hints.toString();
  }

  private static Player player() {
    Player player = mock(Player.class);
    when(player.getUsername()).thenReturn("Fixture");
    when(player.getProtocolVersion()).thenReturn(ProtocolVersion.MINECRAFT_1_16);
    when(player.isActive()).thenReturn(true);
    return player;
  }

  private static List<String> urls(Component component) {
    List<String> result = new ArrayList<>();
    ClickEvent click = component.clickEvent();
    if (click != null && click.action() == ClickEvent.Action.OPEN_URL) {
      result.add(click.value());
    }
    for (Component child : component.children()) {
      result.addAll(urls(child));
    }
    return result;
  }

  private static String text(Component component) {
    StringBuilder result = new StringBuilder();
    if (component instanceof TextComponent text) {
      result.append(text.content());
    }
    for (Component child : component.children()) {
      result.append(text(child));
    }
    return result.toString();
  }

  private static Optional<TextColor> color(Component component, String label) {
    if (component instanceof TextComponent text && text.content().equals(label)) {
      return Optional.ofNullable(component.color());
    }
    for (Component child : component.children()) {
      Optional<TextColor> result = color(child, label);
      if (result.isPresent()) {
        return result;
      }
    }
    return Optional.empty();
  }
}
