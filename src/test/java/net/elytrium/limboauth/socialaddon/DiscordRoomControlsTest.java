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
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.dv8tion.jda.api.interactions.modals.ModalMapping;
import net.dv8tion.jda.api.requests.restaction.interactions.ModalCallbackAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.elytrium.limboauth.socialaddon.DiscordRoomCommands.Request;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DiscordRoomControlsTest {

  private final List<Request> requests = new ArrayList<>();
  private final ReplyCallbackAction reply = mock(ReplyCallbackAction.class, RETURNS_SELF);
  private final DiscordRoomControls controls = new DiscordRoomControls(this.requests::add,
      (room, actor) -> "30".equals(room) && "40".equals(actor),
      (guild, channel, message) -> "10".equals(guild) && "20".equals(channel) && "60".equals(message));

  @Test
  void renders_two_neutral_rows_with_labels_only_on_room_settings() {
    var view = DiscordPanelView.render("70", Map.of(), true);
    assertThat(view.rows()).hasSize(2);
    var top = view.rows().get(0).getButtons();
    var bottom = view.rows().get(1).getButtons();
    assertThat(top).extracting(Button::getId).containsExactly("islandia:room:name", "islandia:room:limit",
        "islandia:room:entry", "islandia:room:visibility");
    assertThat(top).extracting(Button::getLabel).containsExactly("Название", "Лимит", "Вход", "Видимость");
    assertThat(bottom).extracting(Button::getId).containsExactly("islandia:room:allow", "islandia:room:deny",
        "islandia:room:kick", "islandia:room:transfer");
    assertThat(bottom).extracting(Button::getLabel).containsOnly("");
    assertThat(view.rows()).flatExtracting(row -> row.getButtons()).allSatisfy(button -> {
      assertThat(button.getStyle()).isEqualTo(ButtonStyle.SECONDARY);
      assertThat(button.getEmoji()).isNotNull();
    });
    assertThat(view.text()).isEmpty();
    var embed = view.embeds().get(0);
    assertThat(embed.getTitle()).isEqualTo("Приватные комнаты");
    assertThat(embed.getColorRaw()).isEqualTo(0x9186E8);
    assertThat(embed.getDescription()).contains("<#70>");
    assertThat(embed.getFooter().getText()).isEqualTo("Управление доступно только владельцу комнаты.");
    assertThat(embed.getFields()).hasSize(2).allMatch(field -> field.isInline());
    assertThat(embed.getFields().get(0).getName()).isEqualTo("Комната");
    assertThat(embed.getFields().get(1).getName()).isEqualTo("Участники");
    assertThat(embed.getFields().get(0).getValue()).containsSubsequence("**Название**", "**Лимит**", "**Вход**", "**Видимость**");
    assertThat(embed.getFields().get(1).getValue()).containsSubsequence("**Разрешить**", "**Запретить**", "**Выгнать**", "**Передать**");
  }

  @Test
  void entry_and_visibility_are_private_actions_for_the_current_room() {
    var entry = this.button("entry");
    var visibility = this.button("visibility");
    this.controls.onButtonInteraction(entry);
    this.controls.onButtonInteraction(visibility);
    verify(entry).deferReply(true);
    verify(visibility).deferReply(true);
    assertThat(this.requests).extracting(Request::action).containsExactly("entry", "visibility");
    assertThat(this.requests).extracting(Request::channelId).containsOnly("30");
  }

  @Test
  void guest_cannot_open_an_owner_form_even_in_the_right_channel() {
    var event = this.button("name");
    when(event.getMember().getId()).thenReturn("50");
    this.controls.onButtonInteraction(event);
    verify(event, never()).replyModal(any());
    verify(this.reply).setEphemeral(true);
    assertThat(this.requests).isEmpty();
  }

  @Test
  void name_form_binds_room_actor_and_public_message_and_uses_a_private_reply() {
    var button = this.button("name");
    var modal = ArgumentCaptor.forClass(Modal.class);
    when(button.replyModal(any())).thenReturn(mock(ModalCallbackAction.class));
    this.controls.onButtonInteraction(button);
    verify(button).replyModal(modal.capture());
    var event = this.modal(modal.getValue().getId(), "  Команда  ");
    this.controls.onModalInteraction(event);
    verify(event).deferReply(true);
    assertThat(this.requests).singleElement().satisfies(request -> {
      assertThat(request.channelId()).isEqualTo("30");
      assertThat(request.name()).isEqualTo("Команда");
      assertThat(request.valid().getAsBoolean()).isTrue();
    });
  }

  @Test
  void rejects_replaced_panels_changed_rooms_and_injected_form_fields() {
    this.controls.onModalInteraction(this.modal("islandia:room:limit:30:40:61", "3"));
    this.controls.onModalInteraction(this.modal("islandia:room:limit:31:40:60", "4"));
    this.controls.onModalInteraction(this.modal("islandia:room:limit:30:41:60", "5"));
    this.controls.onModalInteraction(this.modal("islandia:room:limit:30:40:60", "100"));
    this.controls.onModalInteraction(this.modal("islandia:room:limit:30:40:60", "-1"));
    this.controls.onModalInteraction(this.modal("islandia:room:name:30:40:60", "@everyone"));
    this.controls.onModalInteraction(this.modal("islandia:room:kick:30:40:60", "50"));
    assertThat(this.requests).isEmpty();
  }

  @Test
  void accepts_unlimited_and_maximum_limit_and_defers_direct_actions_privately() {
    this.controls.onModalInteraction(this.modal("islandia:room:limit:30:40:60", "0"));
    this.controls.onModalInteraction(this.modal("islandia:room:limit:30:40:60", "99"));
    var button = this.button("hide");
    this.controls.onButtonInteraction(button);
    verify(button).deferReply(true);
    assertThat(this.requests).extracting(Request::limit).containsExactly(0, 99, 0);
    assertThat(this.requests).extracting(Request::action).containsExactly("limit", "limit", "hide");
  }

  @Test
  void opens_a_private_user_picker_and_dispatches_only_the_selected_user() {
    this.controls.onButtonInteraction(this.button("allow"));
    verify(this.reply).setEphemeral(true);
    assertThat(this.requests).isEmpty();
    var event = mock(EntitySelectInteractionEvent.class);
    this.prepare(event);
    var user = mock(User.class);
    when(user.getId()).thenReturn("50");
    when(event.getValues()).thenReturn(List.of(user));
    when(event.getComponentId()).thenReturn("islandia:room:allow:30:40:60");
    this.controls.onEntitySelectInteraction(event);
    verify(event).deferReply(true);
    assertThat(this.requests).extracting(Request::targetId).containsExactly("50");
  }

  private ButtonInteractionEvent button(String action) {
    var event = mock(ButtonInteractionEvent.class);
    this.prepare(event);
    when(event.getComponentId()).thenReturn("islandia:room:" + action);
    when(event.getMessageId()).thenReturn("60");
    return event;
  }

  private ModalInteractionEvent modal(String id, String value) {
    var event = mock(ModalInteractionEvent.class);
    this.prepare(event);
    when(event.getModalId()).thenReturn(id);
    var field = mock(ModalMapping.class);
    when(field.getAsString()).thenReturn(value);
    when(event.getValue("value")).thenReturn(field);
    return event;
  }

  private void prepare(IReplyCallback event) {
    var guild = mock(Guild.class);
    var actor = mock(Member.class);
    var voice = mock(GuildVoiceState.class);
    var channel = mock(AudioChannelUnion.class);
    when(event.getGuild()).thenReturn(guild);
    when(guild.getId()).thenReturn("10");
    when(event.getChannelId()).thenReturn("20");
    when(event.getMember()).thenReturn(actor);
    when(actor.getId()).thenReturn("40");
    when(actor.getVoiceState()).thenReturn(voice);
    when(voice.getChannel()).thenReturn(channel);
    when(channel.getId()).thenReturn("30");
    when(event.reply(anyString())).thenReturn(this.reply);
    var deferred = mock(ReplyCallbackAction.class);
    when(event.deferReply(true)).thenReturn(deferred);
    doAnswer(invocation -> {
      invocation.<Consumer<InteractionHook>>getArgument(0).accept(mock(InteractionHook.class));
      return null;
    }).when(deferred).queue(any());
  }
}
