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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.JsonParser;
import net.elytrium.limboauth.socialaddon.Settings;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.telegram.telegrambots.meta.api.objects.Update;

class BotLinkTest {

  private static final String TOKEN = "a".repeat(43);
  private final Settings.MAIN previous = Settings.IMP.MAIN;
  private final BotLinkListener links = mock(BotLinkListener.class);
  private final SocialMessageListener messages = mock(SocialMessageListener.class);

  @BeforeEach
  void configure() {
    Settings.IMP.MAIN = new Settings.MAIN();
    Settings.IMP.MAIN.VK = new Settings.MAIN.VK();
    Settings.IMP.MAIN.TELEGRAM = new Settings.MAIN.TELEGRAM();
  }

  @AfterEach
  void restore_settings() {
    Settings.IMP.MAIN = this.previous;
  }

  @Test
  void vk_accepts_only_private_ref_metadata_and_falls_back_to_regular_text() {
    final var vk = new VKSocial(this.messages, mock(SocialButtonListener.class), this.links);
    when(this.links.receive(DatabaseField.VK_ID, 73L, "", TOKEN)).thenReturn(true);
    final var update = JsonParser.parseString("""
        {"message":{"from_id":73,"peer_id":2000001000,"text":"Начать","ref":"{token}"}}
        """.replace("{token}", TOKEN)).getAsJsonObject();
    vk.onMessageNew(update);
    verifyNoInteractions(this.links, this.messages);
    update.getAsJsonObject("message").addProperty("peer_id", 73L);
    vk.onMessageNew(update);
    verify(this.links).receive(DatabaseField.VK_ID, 73L, "", TOKEN);
    verifyNoInteractions(this.messages);
    update.getAsJsonObject("message").remove("ref");
    vk.onMessageNew(update);
    verify(this.messages).accept("VK_ID", 73L, "Начать");
    verifyNoMoreInteractions(this.links);
  }

  @Test
  void telegram_uses_private_sender_and_does_not_treat_a_group_message_as_consent() throws Exception {
    final var telegram = new TelegramSocial(this.messages, mock(SocialButtonListener.class), this.links);
    when(this.links.receive(DatabaseField.TELEGRAM_ID, 73L, "fixture", TOKEN)).thenReturn(true);
    final var update = new ObjectMapper().readValue("""
        {"update_id":114,"message":{"message_id":57,"chat":{"type":"private","id":74},
          "from":{"id":73,"is_bot":false,"username":"fixture","first_name":"Fixture"},"text":"/start {token}"}}
        """.replace("{token}", TOKEN), Update.class);
    telegram.onUpdate(update);
    verifyNoInteractions(this.links, this.messages);
    update.getMessage().getChat().setId(73L);
    update.getMessage().getChat().setType("group");
    telegram.onUpdate(update);
    verifyNoInteractions(this.links, this.messages);
    update.getMessage().getChat().setType("private");
    telegram.onUpdate(update);
    verify(this.links).receive(DatabaseField.TELEGRAM_ID, 73L, "fixture", TOKEN);
    verifyNoInteractions(this.messages);
    update.getMessage().setText("/start");
    telegram.onUpdate(update);
    verify(this.messages).accept("TELEGRAM_ID", 73L, "/start");
  }

  @Test
  void discord_discovery_checks_exact_application_and_registered_uri_before_offering_oauth() {
    final String callback = "https://islandia.test/api/identity/discord-callback";
    final String payload = "{\"id\":\"123\",\"redirect_uris\":[\"" + callback + "\"]}";
    assertThat(DiscordRedirect.matches(payload, "123", callback, false)).isTrue();
    assertThat(DiscordRedirect.matches(payload, "123", callback + "/", true)).isFalse();
    assertThat(DiscordRedirect.matches(payload, "456", callback, true)).isFalse();
    assertThat(DiscordRedirect.matches("{\"id\":\"123\"}", "123", callback, false)).isFalse();
    assertThat(DiscordRedirect.matches("{\"id\":\"123\"}", "123", callback, true)).isTrue();
  }
}
