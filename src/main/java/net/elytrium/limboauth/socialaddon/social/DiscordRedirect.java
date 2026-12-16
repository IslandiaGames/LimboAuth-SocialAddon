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

package net.elytrium.limboauth.socialaddon.social;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import net.dv8tion.jda.api.JDA;
import okhttp3.Request;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** JDA does not expose redirect_uris. Check the bot's own application once on the provider lifecycle worker. */
final class DiscordRedirect {

  private static final Logger LOGGER = LoggerFactory.getLogger(DiscordRedirect.class);
  private static final int RESPONSE_LIMIT = 128 * 1024;
  private static final int TIMEOUT_SECONDS = 5;

  private DiscordRedirect() {
  }

  static boolean ready(final JDA client, final String token, final String callback, final boolean configured) {
    final var request = new Request.Builder()
        .url("https://discord.com/api/v10/applications/@me")
        .header("Authorization", "Bot " + token)
        .header("User-Agent", "DiscordBot (https://islandia.su, 1.0)")
        .build();
    final var http = client.getHttpClient().newBuilder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).callTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS).build();
    try (var response = http.newCall(request).execute()) {
      final var body = response.body();
      if (!response.isSuccessful() || body == null) {
        LOGGER.warn("Discord OAuth discovery failed status={}", response.code());
        return false;
      }
      final var data = body.byteStream().readNBytes(RESPONSE_LIMIT + 1);
      if (data.length > RESPONSE_LIMIT) {
        LOGGER.warn("Discord OAuth discovery failed reason=oversized_response");
        return false;
      }
      final boolean enabled = matches(new String(data, StandardCharsets.UTF_8), client.getSelfUser().getId(), callback, configured);
      LOGGER.info("Discord OAuth redirect available={}", enabled);
      return enabled;
    } catch (IOException | RuntimeException failure) {
      LOGGER.warn("Discord OAuth discovery failed reason={}", failure.getClass().getSimpleName());
      return false;
    }
  }

  static boolean matches(final String json, final String clientId, final String callback, final boolean configured) {
    final var application = JsonParser.parseString(json).getAsJsonObject();
    if (!application.has("id") || !clientId.equals(application.get("id").getAsString())) {
      return false;
    }
    if (!application.has("redirect_uris")) {
      return configured;
    }
    for (final var uri : application.getAsJsonArray("redirect_uris")) {
      if (uri.isJsonPrimitive() && uri.getAsJsonPrimitive().isString() && callback.equals(uri.getAsString())) {
        return true;
      }
    }
    return false;
  }
}
