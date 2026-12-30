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
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.interactions.IntegrationType;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.DefaultMemberPermissions;
import net.dv8tion.jda.api.interactions.commands.OptionMapping;
import net.dv8tion.jda.api.interactions.commands.build.CommandData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.interactions.ReplyCallbackAction;
import net.elytrium.limboauth.socialaddon.DiscordRoomCommands.Request;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class DiscordRoomCommandsTest {

  @Test
  void registers_only_room_and_never_replaces_the_profile_command() {
    var guild = mock(Guild.class);
    var profile = mock(Command.class);
    when(profile.getType()).thenReturn(Command.Type.USER);
    var created = completed(mock(Command.class));
    when(guild.upsertCommand(any(CommandData.class))).thenReturn(created);
    DiscordRoomCommands.register(guild, List.of(profile), true);
    var command = ArgumentCaptor.forClass(SlashCommandData.class);
    verify(guild).upsertCommand(command.capture());
    assertThat(command.getValue().getName()).isEqualTo("room");
    assertThat(command.getValue().getSubcommands()).extracting(SubcommandData::getName).containsExactly("name", "limit", "lock", "unlock", "kick");
    var room = mock(Command.class);
    when(room.getType()).thenReturn(Command.Type.SLASH);
    when(room.getName()).thenReturn("room");
    when(room.getDescription()).thenReturn(command.getValue().getDescription());
    when(room.getContexts()).thenReturn(EnumSet.of(InteractionContextType.GUILD));
    when(room.getIntegrationTypes()).thenReturn(EnumSet.of(IntegrationType.GUILD_INSTALL));
    when(room.getNameLocalizations()).thenReturn(command.getValue().getNameLocalizations());
    when(room.getDescriptionLocalizations()).thenReturn(command.getValue().getDescriptionLocalizations());
    when(room.getDefaultPermissions()).thenReturn(DefaultMemberPermissions.ENABLED);
    when(room.getSubcommands()).thenReturn(command.getValue().getSubcommands().stream().map(data -> new Command.Subcommand(room, data.toData())).toList());
    DiscordRoomCommands.register(guild, List.of(profile, room), true);
    verify(guild).upsertCommand(any(CommandData.class));
    verify(guild, never()).deleteCommandById(anyString());
    verify(guild, never()).updateCommands();
  }

  @Test
  void disabling_rooms_removes_only_the_room_slash_command() {
    var guild = mock(Guild.class);
    var room = mock(Command.class);
    when(room.getType()).thenReturn(Command.Type.SLASH);
    when(room.getName()).thenReturn("room");
    when(room.getId()).thenReturn("42");
    var other = mock(Command.class);
    when(other.getType()).thenReturn(Command.Type.USER);
    when(other.getName()).thenReturn("room");
    RestAction<Void> deleted = completed(null);
    when(guild.deleteCommandById("42")).thenReturn(deleted);
    DiscordRoomCommands.register(guild, List.of(other, room), false);
    verify(guild).deleteCommandById("42");
    verify(guild, never()).upsertCommand(any(CommandData.class));
  }

  @Test
  void forwards_the_original_voice_channel_and_validated_arguments() {
    var event = interaction();
    var value = mock(OptionMapping.class);
    when(event.getOption("value")).thenReturn(value);
    when(value.getAsString()).thenReturn("  Наша комната  ");
    when(value.getAsLong()).thenReturn(0L, 99L);
    var target = mock(User.class);
    when(target.getId()).thenReturn("7");
    when(value.getAsUser()).thenReturn(target);
    when(event.getOption("user")).thenReturn(value);
    var requests = new ArrayList<Request>();
    var listener = new DiscordRoomCommands(requests::add);
    for (String action : List.of("name", "limit", "limit", "lock", "unlock", "kick")) {
      when(event.getSubcommandName()).thenReturn(action);
      listener.onSlashCommandInteraction(event);
    }
    assertThat(requests).extracting(Request::action).containsExactly("name", "limit", "limit", "lock", "unlock", "kick");
    assertThat(requests).extracting(Request::channelId).containsOnly("42");
    assertThat(requests.get(0).name()).isEqualTo("Наша комната");
    assertThat(requests.get(1).limit()).isZero();
    assertThat(requests.get(2).limit()).isEqualTo(99);
    assertThat(requests.get(5).targetId()).isEqualTo("7");
  }

  @Test
  void invalid_names_limits_and_missing_options_never_reach_the_handler() {
    var event = interaction();
    var value = mock(OptionMapping.class);
    when(event.getOption("value")).thenReturn(value);
    var requests = new ArrayList<Request>();
    var listener = new DiscordRoomCommands(requests::add);
    when(event.getSubcommandName()).thenReturn("name");
    for (String name : List.of("    ", "\nTest", "x".repeat(101), "@everyone", "<@123>", "<#123>", "a\nb")) {
      when(value.getAsString()).thenReturn(name);
      listener.onSlashCommandInteraction(event);
    }
    when(event.getSubcommandName()).thenReturn("limit");
    for (long limit : List.of(-1L, 100L, 4294967296L)) {
      when(value.getAsLong()).thenReturn(limit);
      listener.onSlashCommandInteraction(event);
    }
    when(event.getSubcommandName()).thenReturn("kick");
    listener.onSlashCommandInteraction(event);
    assertThat(requests).isEmpty();
  }

  private static SlashCommandInteractionEvent interaction() {
    var event = mock(SlashCommandInteractionEvent.class);
    when(event.getName()).thenReturn("room");
    when(event.getGuild()).thenReturn(mock(Guild.class));
    var member = mock(Member.class);
    when(event.getMember()).thenReturn(member);
    var state = mock(GuildVoiceState.class);
    when(member.getVoiceState()).thenReturn(state);
    var channel = mock(AudioChannelUnion.class);
    when(state.getChannel()).thenReturn(channel);
    when(channel.getId()).thenReturn("42");
    var deferred = mock(ReplyCallbackAction.class);
    when(event.deferReply(true)).thenReturn(deferred);
    var hook = mock(InteractionHook.class, RETURNS_DEEP_STUBS);
    doAnswer(invocation -> {
      invocation.<Consumer<InteractionHook>>getArgument(0).accept(hook);
      return null;
    }).when(deferred).queue(any());
    return event;
  }

  @SuppressWarnings("unchecked")
  private static <T> RestAction<T> completed(T value) {
    var action = (RestAction<T>) mock(RestAction.class);
    when(action.timeout(12, TimeUnit.SECONDS)).thenReturn(action);
    when(action.submit()).thenReturn(CompletableFuture.completedFuture(value));
    return action;
  }
}
