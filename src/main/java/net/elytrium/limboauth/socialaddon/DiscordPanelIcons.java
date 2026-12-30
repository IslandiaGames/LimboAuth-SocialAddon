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

import static net.elytrium.limboauth.socialaddon.DiscordAssignments.await;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Icon;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.elytrium.limboauth.socialaddon.DiscordPanelView.Control;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

// Only the panel worker owns this catalog. Never create guild emojis or mutate unrelated application assets.
final class DiscordPanelIcons {

  private static final Logger LOGGER = LoggerFactory.getLogger(DiscordPanelIcons.class);
  private static final Duration REFRESH = Duration.ofHours(6);
  private static final Duration RETRY = Duration.ofMinutes(10);
  private final Clock clock;
  private Instant refreshAt = Instant.MIN;
  private String bot = "";
  private Map<Control, Emoji> icons = Map.of();

  DiscordPanelIcons(Clock clock) {
    this.clock = clock;
  }

  Map<Control, Emoji> resolve(JDA client, BooleanSupplier current) {
    String identity = client.getSelfUser().getId();
    var now = this.clock.instant();
    if (identity.equals(this.bot) && now.isBefore(this.refreshAt)) {
      return this.icons;
    }
    try {
      var resolved = this.load(client, current);
      if (current.getAsBoolean()) {
        this.bot = identity;
        this.icons = resolved;
        this.refreshAt = now.plus(REFRESH);
      }
    } catch (IOException | RuntimeException failure) {
      if (current.getAsBoolean()) {
        this.bot = identity;
        this.icons = Map.of();
        this.refreshAt = now.plus(RETRY);
        LOGGER.warn("Discord room icons unavailable, using Unicode reason={}", failure.getClass().getSimpleName());
      }
    }
    return this.icons;
  }

  private Map<Control, Emoji> load(JDA client, BooleanSupplier current) throws IOException {
    var present = new HashMap<String, Long>();
    for (var emoji : await(client.retrieveApplicationEmojis().addCheck(current))) {
      present.put(emoji.getName(), emoji.getIdLong());
    }
    var result = new EnumMap<Control, Emoji>(Control.class);
    for (var control : Control.values()) {
      if (!current.getAsBoolean()) {
        return Map.of();
      }
      String name = control.emojiName();
      var id = present.get(name);
      if (id == null) {
        id = await(client.createApplicationEmoji(name, icon(control)).addCheck(current)).getIdLong();
      }
      result.put(control, Emoji.fromCustom(name, id, false));
    }
    return Map.copyOf(result);
  }

  private static Icon icon(Control control) throws IOException {
    try (var stream = DiscordPanelIcons.class.getResourceAsStream(control.asset())) {
      if (stream == null) {
        throw new IOException("Missing room icon " + control.asset());
      }
      return Icon.from(stream);
    }
  }
}
