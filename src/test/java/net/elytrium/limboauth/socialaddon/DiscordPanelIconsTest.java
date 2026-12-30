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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Icon;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.emoji.ApplicationEmoji;
import net.dv8tion.jda.api.requests.RestAction;
import net.elytrium.limboauth.socialaddon.DiscordPanelView.Control;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DiscordPanelIconsTest {

  private final Clock clock = Clock.fixed(Instant.EPOCH, ZoneOffset.UTC);
  private final DiscordPanelIcons catalog = new DiscordPanelIcons(this.clock);
  private final JDA client = mock(JDA.class);
  private final List<ApplicationEmoji> assets = new ArrayList<>();

  @BeforeEach
  void prepare() {
    var bot = mock(SelfUser.class);
    when(bot.getId()).thenReturn("80");
    when(this.client.getSelfUser()).thenReturn(bot);
    var lookup = result(this.assets);
    when(this.client.retrieveApplicationEmojis()).thenReturn(lookup);
    when(this.client.createApplicationEmoji(anyString(), any(Icon.class))).thenAnswer(call -> {
      var item = mock(ApplicationEmoji.class);
      when(item.getIdLong()).thenReturn(100L + this.assets.size());
      when(item.getName()).thenReturn(call.getArgument(0));
      this.assets.add(item);
      return result(item);
    });
  }

  @Test
  void installs_eight_packaged_icons_once_and_reuses_them_after_restart() {
    var icons = this.catalog.resolve(this.client, () -> true);
    assertThat(icons).hasSize(8);
    assertThat(this.catalog.resolve(this.client, () -> true)).isEqualTo(icons);
    verify(this.client).retrieveApplicationEmojis();
    var restarted = new DiscordPanelIcons(this.clock);
    assertThat(restarted.resolve(this.client, () -> true)).isEqualTo(icons);
    verify(this.client, times(8)).createApplicationEmoji(anyString(), any(Icon.class));
    var view = DiscordPanelView.render("300", icons, true);
    for (var control : Control.values()) {
      var emoji = icons.get(control);
      assertThat(emoji.getFormatted()).startsWith("<:" + control.emojiName() + ":");
      assertThat(view.rows()).flatExtracting(row -> row.getButtons()).anyMatch(button -> emoji.equals(button.getEmoji()));
      assertThat(view.embeds().get(0).getFields()).anyMatch(field -> field.getValue().contains(emoji.getFormatted()));
    }
  }

  @Test
  void stale_panel_cannot_upload_or_cache_assets() {
    assertThat(this.catalog.resolve(this.client, () -> false)).isEmpty();
    verify(this.client, never()).createApplicationEmoji(anyString(), any(Icon.class));
    assertThat(this.catalog.resolve(this.client, () -> true)).hasSize(8);
    verify(this.client).createApplicationEmoji(eq(Control.ENTRY.emojiName()), any(Icon.class));
  }

  @SuppressWarnings("unchecked")
  private static <T> RestAction<T> result(T value) {
    RestAction<T> request = mock(RestAction.class, RETURNS_SELF);
    when(request.submit()).thenReturn(CompletableFuture.completedFuture(value));
    return request;
  }
}
