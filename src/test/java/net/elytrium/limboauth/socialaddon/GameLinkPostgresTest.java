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
import static org.mockito.Mockito.timeout;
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
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
    MISSING,
    OCCUPIED,
    DISCONNECTED
  }

  @ParameterizedTest
  @EnumSource(Reservation.class)
  void discord_requires_both_consents_and_releases_the_exact_reservation_even_on_disconnect(final Reservation reservation) throws Exception {
    final var settings = Settings.IMP.MAIN;
    Settings.IMP.MAIN = new Settings.MAIN();
    try (var source = TestConnectionSource.open()) {
      TableUtils.createTable(source, SocialPlayer.class);
      try {
        this.exercise(DaoManager.createDao(source, SocialPlayer.class), reservation);
      } finally {
        TableUtils.dropTable(source, SocialPlayer.class, false);
      }
    } finally {
      Settings.IMP.MAIN = settings;
    }
  }

  @SuppressWarnings("unchecked")
  private void exercise(final Dao<SocialPlayer, String> socials, final Reservation reservation) throws Exception {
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
    server.createContext("/internal/identity/channel-chang", exchange -> {
      try (exchange) {
        final String path = exchange.getRequestURI().getPath();
        final var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        calls.put(path, JSON.fromJson(body, JsonObject.class));
        if (reservation == Reservation.DISCONNECTED) {
          when(owner.isActive()).thenReturn(false);
        }
        final String result = reservation == Reservation.MISSING ? "{}" : JSON.toJson(Map.of("operation", operation));
        final byte[] bytes = result.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      }
    });
    server.start();
    final var service = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    try (var bridge = new GameIdentity(addon, auth, socials, mock(LimboFactory.class), KEY, service,
        "https://islandia.test/account/", new InetSocketAddress("127.0.0.1", 0))) {
      bridge.linkCache().admit(owner, true, true);
      final String token = bridge.linkCache().issue(owner, DatabaseField.DISCORD_ID).orElseThrow();
      final var preview = post(bridge, "discord/link-preview", Map.of("token", token));
      assertThat(preview.statusCode()).isEqualTo(200);
      assertThat(JSON.fromJson(preview.body(), JsonObject.class))
          .isEqualTo(JSON.toJsonTree(Map.of("nickname", "Fixture", "clientId", "123")));
      final var request = Map.of("token", token, "discordId", "456", "username", "provider.user");
      assertThat(post(bridge, "discord/link", request).statusCode()).isEqualTo(200);
      assertThat(post(bridge, "discord/link", request).statusCode()).isEqualTo(422);
      assertThat(calls).isEmpty();
      assertThat(socials.countOf()).isZero();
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
      assertThat(calls.get("/internal/identity/channel-changing")).isEqualTo(JSON.toJsonTree(Map.of("id", id, "field", "DISCORD_ID")));
      if (reservation == Reservation.MISSING) {
        assertThat(calls).hasSize(1);
      } else {
        assertThat(calls.get("/internal/identity/channel-changed")).isEqualTo(JSON.toJsonTree(Map.of("id", id, "operation", operation)));
      }
      if (reservation == Reservation.SUCCESS) {
        assertThat(socials.queryForId("fixture").getDiscordID()).isEqualTo(456L);
        verify(manager).registerHook("DISCORD_ID", 456L);
      } else {
        assertThat(socials.countOf()).isZero();
      }
    } finally {
      server.stop(0);
    }
  }

  private static HttpResponse<String> post(final GameIdentity bridge, final String action, final Map<String, String> payload) throws Exception {
    final var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + bridge.port() + "/v1/" + action))
        .timeout(Duration.ofSeconds(5)).header("Authorization", "Bearer " + KEY).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(payload), StandardCharsets.UTF_8)).build();
    return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
  }
}
