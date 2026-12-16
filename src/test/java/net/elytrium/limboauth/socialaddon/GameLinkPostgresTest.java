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
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import com.velocitypowered.api.proxy.Player;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.elytrium.limboapi.api.LimboFactory;
import net.elytrium.limboauth.LimboAuth;
import net.elytrium.limboauth.model.RegisteredPlayer;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.socialaddon.social.DiscordSocial;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.DaoManager;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.table.TableUtils;
import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;

@EnabledIfEnvironmentVariable(named = "ISLANDIA_SOCIAL_TEST_JDBC_URL",
    matches = "jdbc:postgresql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/islandia_social_unlink_test",
    disabledReason = "Requires a dedicated local PostgreSQL database named islandia_social_unlink_test")
class GameLinkPostgresTest {

  private static final String KEY = "test-only-identity-service-key-00000000";
  private static final Gson JSON = new Gson();

  private enum Reservation {
    SUCCESS,
    SEPARATE_APPROVAL,
    MISSING,
    OCCUPIED,
    DISCONNECTED
  }

  @ParameterizedTest
  @EnumSource(Reservation.class)
  void discord_requires_both_consents_and_releases_the_exact_reservation_even_on_disconnect(final Reservation reservation) throws Exception {
    this.exercise(DatabaseField.DISCORD_ID, reservation);
  }

  @Test
  void trusted_vk_requires_existing_channel_approval_and_the_next_link_uses_the_updated_version() throws Exception {
    this.exercise(DatabaseField.VK_ID, Reservation.SEPARATE_APPROVAL);
  }

  private void exercise(final DatabaseField field, final Reservation reservation) throws Exception {
    final var settings = Settings.IMP.MAIN;
    Settings.IMP.MAIN = new Settings.MAIN();
    try (var source = TestConnectionSource.open()) {
      TableUtils.createTable(source, SocialPlayer.class);
      try {
        this.exercise(DaoManager.createDao(source, SocialPlayer.class), field, reservation);
      } finally {
        TableUtils.dropTable(source, SocialPlayer.class, false);
      }
    } finally {
      Settings.IMP.MAIN = settings;
    }
  }

  @SuppressWarnings("unchecked")
  private void exercise(final Dao<SocialPlayer, String> socials, final DatabaseField field, final Reservation reservation) throws Exception {
    final var addon = mock(Addon.class);
    final var manager = mock(SocialManager.class);
    final var discord = mock(DiscordSocial.class);
    when(addon.getSocialManager()).thenReturn(manager);
    when(manager.discord()).thenReturn(discord);
    when(discord.oauthClient()).thenReturn(Optional.of("123"));
    final var auth = mock(LimboAuth.class);
    final var accounts = (Dao<RegisteredPlayer, String>) mock(Dao.class);
    final UUID id = UUID.randomUUID();
    final var account = mock(RegisteredPlayer.class);
    when(account.getUuid()).thenReturn(id.toString());
    when(auth.getPlayerDao()).thenReturn(accounts);
    when(accounts.queryForId("fixture")).thenReturn(account);
    final var owner = mock(Player.class);
    when(owner.getUsername()).thenReturn("Fixture");
    when(owner.getUniqueId()).thenReturn(id);
    when(owner.isActive()).thenReturn(true);
    final var calls = new ConcurrentHashMap<String, JsonObject>();
    final UUID operation = UUID.randomUUID();
    final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
    server.createContext("/internal/identity/", exchange -> {
      try (exchange) {
        final String path = exchange.getRequestURI().getPath();
        final var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        calls.put(path, JSON.fromJson(body, JsonObject.class));
        if (reservation == Reservation.DISCONNECTED) {
          when(owner.isActive()).thenReturn(false);
        }
        final String result = reservation == Reservation.MISSING ? "{}" : JSON.toJson(Map.of("operation", operation, "credentialVersion", 8L));
        final byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    final var service = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    try (var bridge = new GameIdentity(addon, auth, socials, mock(LimboFactory.class), KEY, service,
        "https://islandia.test/account/", new InetSocketAddress("127.0.0.1", 0))) {
      final boolean approval = reservation == Reservation.SEPARATE_APPROVAL;
      bridge.linkCache().admit(owner, !approval, true, approval ? OptionalLong.of(7L) : OptionalLong.empty());
      if (field == DatabaseField.VK_ID) {
        checkVkApproval(bridge, socials, manager, owner, calls);
        return;
      }
      final String token = bridge.linkCache().issue(owner, DatabaseField.DISCORD_ID).orElseThrow();
      final var preview = post(bridge, "discord/link-preview", Map.of("token", token));
      assertThat(preview.statusCode()).isEqualTo(200);
      final var expected = approval ? Map.of("nickname", "Fixture", "clientId", "123", "gameId", id, "approvalVersion", 7L)
          : Map.of("nickname", "Fixture", "clientId", "123");
      assertThat(JSON.fromJson(preview.body(), JsonObject.class)).isEqualTo(JSON.toJsonTree(expected));
      final var request = new HashMap<String, Object>(Map.of("token", token, "discordId", "456", "username", "provider.user"));
      if (approval) {
        checkTelegramDelivery(bridge, socials, manager, id, token);
        assertThat(post(bridge, "discord/link", request).statusCode()).isEqualTo(422);
        request.put("approvalVersion", 6L);
        assertThat(post(bridge, "discord/link", request).statusCode()).isEqualTo(422);
        verify(owner, never()).sendMessage(any(Component.class));
        request.put("approvalVersion", 7L);
      }
      assertThat(post(bridge, "discord/link", request).statusCode()).isEqualTo(200);
      assertThat(post(bridge, "discord/link", request).statusCode()).isEqualTo(422);
      assertThat(calls).isEmpty();
      if (approval) {
        assertThat(socials.queryForId("fixture").getDiscordID()).isNull();
      } else {
        assertThat(socials.countOf()).isZero();
      }
      if (reservation == Reservation.OCCUPIED) {
        final var existing = new SocialPlayer("fixture");
        existing.setDiscordID(789L);
        socials.create(existing);
      }
      final var prompt = ArgumentCaptor.forClass(Component.class);
      verify(owner).sendMessage(prompt.capture());
      final var confirm = prompt.getValue().children().stream().map(Component::clickEvent).filter(Objects::nonNull).findFirst().orElseThrow();
      bridge.decideLink(owner, confirm.value().split(" ")[2], true);
      verify(owner, timeout(5000).times(2)).sendMessage(any(Component.class));
      if (reservation == Reservation.OCCUPIED) {
        assertThat(calls).isEmpty();
        assertThat(socials.queryForId("fixture").getDiscordID()).isEqualTo(789L);
        return;
      }
      final var change = approval ? Map.of("id", id, "field", "DISCORD_ID", "approvalVersion", 7L) : Map.of("id", id, "field", "DISCORD_ID");
      assertThat(calls.get("/internal/identity/channel-changing")).isEqualTo(JSON.toJsonTree(change));
      if (reservation == Reservation.MISSING) {
        assertThat(calls).hasSize(1);
      } else {
        assertThat(calls.get("/internal/identity/channel-changed")).isEqualTo(JSON.toJsonTree(Map.of("id", id, "operation", operation)));
      }
      if (reservation == Reservation.SUCCESS || approval) {
        assertThat(socials.queryForId("fixture").getDiscordID()).isEqualTo(456L);
        verify(manager).registerHook("DISCORD_ID", 456L);
        verify(addon).socialLinksChanged("fixture");
        final var unlink = Map.of("nickname", "Fixture", "id", id, "token", "", "field", "DISCORD_ID");
        assertThat(post(bridge, "channel", unlink).statusCode()).isEqualTo(200);
        assertThat(socials.queryForId("fixture").getDiscordID()).isNull();
        verify(addon, times(2)).socialLinksChanged("fixture");
      } else {
        assertThat(socials.countOf()).isZero();
      }
    } finally {
      server.stop(0);
    }
  }

  private static void checkVkApproval(final GameIdentity bridge, final Dao<SocialPlayer, String> socials, final SocialManager manager,
                                      final Player owner, final Map<String, JsonObject> calls) throws Exception {
    final var existing = new SocialPlayer("fixture");
    existing.setTelegramID(321L);
    socials.create(existing);
    final var cache = bridge.linkCache();
    final String link = cache.issue(owner, DatabaseField.VK_ID).orElseThrow();
    final var bot = cache.reserve(link, new SocialLinkCache.Contact(DatabaseField.VK_ID, 987L, ""));
    assertThat(bridge.gameLinks().decideBot("VK_ID", 987L, "link_yes:" + bot.token())).isTrue();
    final var send = "/internal/identity/bot-link-approval";
    await().atMost(Duration.ofSeconds(5)).until(() -> calls.containsKey(send));
    final var ticket = calls.get(send).get("token").getAsString();
    assertThat(ticket).isNotIn(bot.token(), link);
    final var preview = post(bridge, "channel-approval-preview", Map.of("token", ticket));
    final var expected = Map.of("gameId", owner.getUniqueId(), "nickname", "Fixture", "service", "VK_ID", "username", "ID 987", "approvalVersion", 7L);
    assertThat(JSON.fromJson(preview.body(), JsonObject.class)).isEqualTo(JSON.toJsonTree(expected));
    when(manager.sendTelegram(321L, "Confirm VK")).thenReturn(true);
    final var message = Map.of("id", owner.getUniqueId(), "nickname", "Fixture", "token", ticket, "message", "Confirm VK");
    assertThat(post(bridge, "channel-approval-telegram", message).body()).isEqualTo("true");
    verify(manager).sendTelegram(321L, "Confirm VK");
    assertThat(post(bridge, "channel-approve", Map.of("token", ticket, "approvalVersion", 6L)).statusCode()).isEqualTo(422);
    verify(owner, never()).sendMessage(any(Component.class));
    final var approval = Map.of("token", ticket, "approvalVersion", 7L);
    assertThat(post(bridge, "channel-approve", approval).statusCode()).isEqualTo(200);
    assertThat(post(bridge, "channel-approve", approval).statusCode()).isEqualTo(422);
    assertThat(socials.queryForId("fixture").getVkID()).isNull();
    final var prompt = ArgumentCaptor.forClass(Component.class);
    verify(owner).sendMessage(prompt.capture());
    final var confirm = prompt.getValue().children().stream().map(Component::clickEvent).filter(Objects::nonNull).findFirst().orElseThrow();
    bridge.decideLink(owner, confirm.value().split(" ")[2], true);
    verify(owner, timeout(5000).times(2)).sendMessage(any(Component.class));
    final var change = Map.of("id", owner.getUniqueId(), "field", "VK_ID", "approvalVersion", 7L);
    assertThat(calls.get("/internal/identity/channel-changing")).isEqualTo(JSON.toJsonTree(change));
    assertThat(socials.queryForId("fixture").getVkID()).isEqualTo(987L);
    assertThat(socials.queryForId("fixture").getTelegramID()).isEqualTo(321L);
    final var next = cache.issue(owner, DatabaseField.DISCORD_ID).orElseThrow();
    assertThat(cache.previewDiscord(next).approvalVersion()).hasValue(8L);
  }

  private static void checkTelegramDelivery(final GameIdentity bridge, final Dao<SocialPlayer, String> socials, final SocialManager manager,
                                            final UUID id, final String token) throws Exception {
    final var payload = Map.of("id", id, "nickname", "Fixture", "token", token, "message", "Confirm provider.user");
    final var existing = new SocialPlayer("fixture");
    existing.setVkID(789L);
    socials.create(existing);
    assertThat(post(bridge, "discord/link-telegram", payload).body()).isEqualTo("false");
    existing.setTelegramID(321L);
    socials.update(existing);
    when(manager.sendTelegram(321L, "Confirm provider.user")).thenReturn(true);
    assertThat(post(bridge, "discord/link-telegram", payload).body()).isEqualTo("true");
    verify(manager).sendTelegram(321L, "Confirm provider.user");
    verify(manager, never()).broadcastMessage(any(SocialPlayer.class), any(String.class));
  }

  private static HttpResponse<String> post(final GameIdentity bridge, final String action, final Map<String, ?> payload) throws Exception {
    final var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bridge.port() + "/v1/" + action))
        .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + KEY).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(payload), StandardCharsets.UTF_8)).build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
