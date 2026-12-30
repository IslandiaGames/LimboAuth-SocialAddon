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
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.events.StatusChangeEvent;
import net.dv8tion.jda.api.events.session.ReadyEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.requests.CloseCode;
import org.junit.jupiter.api.Test;

class DiscordSocialTest {

  @Test
  void waits_for_connected_status_even_when_the_ready_event_arrives_first() {
    var ready = new CountDownLatch(1);
    var denied = mock(Runnable.class);
    var listener = DiscordSocial.connectionListener(ready, denied);
    listener.onEvent(mock(ReadyEvent.class));
    assertThat(ready.getCount()).isOne();
    listener.onEvent(new StatusChangeEvent(mock(JDA.class), JDA.Status.CONNECTED, JDA.Status.LOADING_SUBSYSTEMS));
    assertThat(ready.getCount()).isZero();
    verifyNoInteractions(denied);
  }

  @Test
  void disables_member_cache_only_when_discord_rejects_the_intent() {
    var denied = mock(Runnable.class);
    var ready = new CountDownLatch(1);
    var event = mock(ShutdownEvent.class);
    when(event.getCloseCode()).thenReturn(CloseCode.SESSION_TIMEOUT, CloseCode.DISALLOWED_INTENTS);
    DiscordSocial.connectionListener(ready, denied).onEvent(event);
    assertThat(ready.getCount()).isZero();
    verifyNoInteractions(denied);
    var retry = new CountDownLatch(1);
    DiscordSocial.connectionListener(retry, denied).onEvent(event);
    assertThat(retry.getCount()).isZero();
    verify(denied).run();
  }
}
