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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.elytrium.limboapi.api.LimboFactory;
import net.elytrium.limboauth.LimboAuth;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(20)
class GameIdentityTransportTest {

  private static final String KEY = "test-only-identity-service-key-00000000";
  private static final String SECRET = "upstream-private-response-fixture";
  private static final String PLAYER = "452044ba-63ad-4ee6-8383-4020cab4f9a3";

  @Test
  void explicit_sync_requires_the_service_key_and_a_nonempty_bounded_recipient_list() throws Exception {
    var groups = mock(StaffGroupSync.class);
    try (var fixture = new Fixture(groups); var client = HttpClient.newHttpClient()) {
      var denied = client.send(fixture.syncRequest("wrong", "{\"recipients\":[\"" + PLAYER + "\"]}"), HttpResponse.BodyHandlers.ofString());
      assertThat(denied.statusCode()).isEqualTo(403);
      var empty = client.send(fixture.syncRequest(KEY, "{\"recipients\":[]}"), HttpResponse.BodyHandlers.ofString());
      assertThat(empty.statusCode()).isEqualTo(422);
      var duplicate = client.send(fixture.syncRequest(KEY, "{\"recipients\":[\"" + PLAYER + "\",\"" + PLAYER + "\"]}"),
          HttpResponse.BodyHandlers.ofString());
      assertThat(duplicate.statusCode()).isEqualTo(422);
      verifyNoInteractions(groups);
    }
  }

  @Test
  void explicit_sync_acks_only_after_the_saved_group_is_applied() throws Exception {
    var groups = mock(StaffGroupSync.class);
    var applying = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    doAnswer(call -> {
      applying.countDown();
      assertThat(finish.await(5, TimeUnit.SECONDS)).isTrue();
      return null;
    }).when(groups).apply(any(JsonObject.class), eq(Set.of(UUID.fromString(PLAYER))));
    try (var fixture = new Fixture(groups); var client = HttpClient.newHttpClient()) {
      var response = client.sendAsync(fixture.syncRequest(KEY, "{\"recipients\":[\"" + PLAYER + "\"]}"), HttpResponse.BodyHandlers.ofString());
      try {
        assertThat(applying.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(response.isDone()).isFalse();
      } finally {
        finish.countDown();
      }
      assertThat(response.get(5, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
      assertThat(response.get().body()).isEqualTo("true");
      verify(groups).apply(any(JsonObject.class), eq(Set.of(UUID.fromString(PLAYER))));
    }
  }

  @Test
  void failed_explicit_sync_returns_unavailable_and_the_next_request_can_retry() throws Exception {
    var groups = mock(StaffGroupSync.class);
    doThrow(new IllegalStateException("storage unavailable")).doNothing().when(groups).apply(any(JsonObject.class), any());
    try (var fixture = new Fixture(groups); var client = HttpClient.newHttpClient()) {
      var request = fixture.syncRequest(KEY, "{\"recipients\":[\"" + PLAYER + "\"]}");
      assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(503);
      assertThat(client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
    }
  }

  @Test
  void reports_http_status_without_exposing_remote_bodies_or_service_credentials() throws Exception {
    try (var fixture = new Fixture()) {
      for (int status : new int[]{403, 404, 503}) {
        fixture.respond(status, SECRET + " " + KEY);
        assertGroupFailure(fixture.identity, "http_" + status);
      }
    }
  }

  @Test
  void rejects_success_statuses_without_a_complete_group_snapshot() throws Exception {
    try (var fixture = new Fixture()) {
      for (int status : new int[]{202, 204}) {
        fixture.respond(status, "{}");
        assertGroupFailure(fixture.identity, "http_" + status);
      }
    }
  }

  @Test
  void rejects_empty_null_and_malformed_group_snapshots() throws Exception {
    try (var fixture = new Fixture()) {
      for (String body : List.of("", " \n", "null", "[]", "[\"" + SECRET + "\"]", "true", "\"" + SECRET + "\"", "{broken:" + SECRET)) {
        fixture.respond(200, body);
        assertGroupFailure(fixture.identity, "invalid_response");
      }
    }
  }

  @Test
  void accepts_complete_group_snapshots_and_preserves_an_explicit_default_group() throws Exception {
    try (var fixture = new Fixture()) {
      assertThat(fixture.identity.post("groups", Map.of()).entrySet()).isEmpty();
      fixture.respond(200, "{\"" + PLAYER + "\":[\"default\"]}");
      var snapshot = fixture.identity.post("groups", Map.of());
      assertThat(snapshot.keySet()).containsExactly(PLAYER);
      assertThat(snapshot.getAsJsonArray(PLAYER)).hasSize(1);
      assertThat(snapshot.getAsJsonArray(PLAYER).get(0).getAsString()).isEqualTo("default");
    }
  }

  @Test
  void succeeds_on_the_next_request_after_a_temporary_service_failure() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.respond(503, SECRET);
      assertGroupFailure(fixture.identity, "http_503");
      fixture.respond(200, "{\"" + PLAYER + "\":[\"vip\"]}");
      var snapshot = fixture.identity.post("groups", Map.of());
      assertThat(snapshot.getAsJsonArray(PLAYER).get(0).getAsString()).isEqualTo("vip");
    }
  }

  @Test
  void reports_a_connection_failure_when_the_identity_service_is_unreachable() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.service.stop(0);
      assertGroupFailure(fixture.identity, "io_ConnectException");
    }
  }

  @Test
  void preserves_the_interrupt_flag_when_a_request_is_cancelled() throws Exception {
    try (var fixture = new Fixture()) {
      Thread.currentThread().interrupt();
      try {
        assertGroupFailure(fixture.identity, "interrupted");
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        // Do not leak the intentionally interrupted state into the next JUnit test.
        Thread.interrupted();
      }
    }
  }

  @Test
  void preserves_empty_successes_and_expired_polls_for_other_identity_actions() throws Exception {
    try (var fixture = new Fixture()) {
      fixture.respond(204, "");
      assertThat(fixture.identity.post("changed", Map.of()).entrySet()).isEmpty();
      fixture.respond(409, SECRET);
      var expired = fixture.identity.post("poll", Map.of());
      assertThat(expired.keySet()).containsExactly("state");
      assertThat(expired.get("state").getAsString()).isEqualTo("expired");
    }
  }

  private static void assertGroupFailure(GameIdentity identity, String reason) {
    assertThatThrownBy(() -> identity.post("groups", Map.of())).isInstanceOf(IllegalStateException.class)
        .hasMessage("Identity request failed: action=groups reason=" + reason).satisfies(failure -> {
          var trace = new StringWriter();
          try (var writer = new PrintWriter(trace)) {
            failure.printStackTrace(writer);
          }
          assertThat(trace.toString()).doesNotContain(SECRET, KEY);
        });
  }

  @SuppressWarnings("unchecked")
  private static GameIdentity bridge(URI service, StaffGroupSync groups) throws IOException {
    var socials = (Dao<SocialPlayer, String>) mock(Dao.class);
    return new GameIdentity(mock(Addon.class), mock(LimboAuth.class), socials, mock(LimboFactory.class), KEY, service,
        "https://islandia.test/account/", new InetSocketAddress("127.0.0.1", 0), groups);
  }

  private record Response(int status, String body) { }

  private static final class Fixture implements AutoCloseable {

    private final HttpServer service;
    private final GameIdentity identity;
    private final AtomicReference<Response> response = new AtomicReference<>(new Response(200, "{}"));

    private Fixture() throws IOException {
      this(new StaffGroupSync());
    }

    private Fixture(StaffGroupSync groups) throws IOException {
      this.service = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      this.service.createContext("/internal/identity/", this::exchange);
      try {
        this.identity = bridge(URI.create("http://127.0.0.1:" + this.service.getAddress().getPort()), groups);
        this.service.start();
      } catch (IOException | RuntimeException failure) {
        this.service.stop(0);
        throw failure;
      }
    }

    private HttpRequest syncRequest(String key, String body) {
      return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + this.identity.port() + "/v1/groups/sync"))
          .header("Authorization", "Bearer " + key).POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    private void respond(int status, String body) {
      this.response.set(new Response(status, body));
    }

    private void exchange(HttpExchange exchange) throws IOException {
      try (exchange) {
        exchange.getRequestBody().readAllBytes();
        var result = this.response.get();
        byte[] bytes = result.body().getBytes(StandardCharsets.UTF_8);
        boolean hasBody = result.status() != 204 && bytes.length > 0;
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(result.status(), hasBody ? bytes.length : -1);
        if (hasBody) {
          exchange.getResponseBody().write(bytes);
        }
      }
    }

    @Override
    public void close() {
      try {
        this.identity.close();
      } finally {
        this.service.stop(0);
      }
    }
  }
}
