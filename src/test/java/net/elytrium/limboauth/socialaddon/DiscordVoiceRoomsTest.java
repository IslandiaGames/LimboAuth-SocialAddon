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
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.Category;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.managers.channel.concrete.VoiceChannelManager;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.ChannelAction;
import net.elytrium.limboauth.socialaddon.DiscordRoomCommands.Request;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.Room;
import net.elytrium.limboauth.socialaddon.DiscordVoiceRooms.Settings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class DiscordVoiceRoomsTest {

  private static final long CONNECT = Permission.VOICE_CONNECT.getRawValue();
  private static final long SPEAK = Permission.VOICE_SPEAK.getRawValue();
  private static final String CONFIG = """
      {"voiceRooms":{"enabled":true,"channelId":"20","userLimit":5}}
      """;
  private final JDA client = mock(JDA.class);
  private final Guild guild = mock(Guild.class);
  private final Category category = mock(Category.class);
  private final VoiceChannel source = mock(VoiceChannel.class, withSettings().extraInterfaces(AudioChannelUnion.class));
  private final VoiceChannel room = mock(VoiceChannel.class, withSettings().extraInterfaces(AudioChannelUnion.class));
  private final VoiceChannelManager manager = mock(VoiceChannelManager.class, RETURNS_SELF);
  private final Member bot = mock(Member.class);
  private final Member owner = mock(Member.class);
  private final Member guest = mock(Member.class);
  private final GuildVoiceState voice = mock(GuildVoiceState.class);
  private final GuildVoiceState otherVoice = mock(GuildVoiceState.class);
  private Path file;
  private DiscordVoiceRooms rooms;

  @BeforeEach
  void prepare(@TempDir Path directory) {
    this.file = directory.resolve("rooms.json");
    this.rooms = new DiscordVoiceRooms(() -> this.client, this.file);
    when(this.client.getGuildById("10")).thenReturn(this.guild);
    when(this.client.getGatewayIntents()).thenReturn(EnumSet.of(GatewayIntent.GUILD_VOICE_STATES));
    when(this.guild.getId()).thenReturn("10");
    when(this.guild.getIdLong()).thenReturn(10L);
    when(this.guild.getSelfMember()).thenReturn(this.bot);
    when(this.bot.getIdLong()).thenReturn(99L);
    when(this.bot.hasPermission(this.category, Permission.MANAGE_ROLES)).thenReturn(true);
    when(this.bot.hasPermission(this.category, Permission.MANAGE_CHANNEL)).thenReturn(true);
    when(this.bot.hasPermission(this.source, Permission.VIEW_CHANNEL, Permission.VOICE_CONNECT, Permission.VOICE_MOVE_OTHERS,
        Permission.MANAGE_CHANNEL, Permission.MANAGE_PERMISSIONS)).thenReturn(true);
    when(this.guild.getVoiceChannelById("20")).thenReturn(this.source);
    when(this.guild.getVoiceChannelById("30")).thenReturn(this.room);
    when(this.guild.getVoiceChannels()).thenReturn(List.of(this.source, this.room));
    when(this.source.getId()).thenReturn("20");
    when(this.source.getName()).thenReturn("+");
    when(this.source.getGuild()).thenReturn(this.guild);
    when(this.source.getParentCategory()).thenReturn(this.category);
    when(this.category.getName()).thenReturn("Голосовые каналы");
    when(this.room.getGuild()).thenReturn(this.guild);
    when(this.room.getId()).thenReturn("30");
    when(this.room.getManager()).thenReturn(this.manager);
    when(this.manager.submit()).thenReturn(CompletableFuture.completedFuture(null));
    when(this.guild.getMemberById("40")).thenReturn(this.owner);
    when(this.owner.getId()).thenReturn("40");
    when(this.owner.getIdLong()).thenReturn(40L);
    when(this.owner.getEffectiveName()).thenReturn("grnstay");
    when(this.owner.getUser()).thenReturn(mock(User.class));
    when(this.owner.getVoiceState()).thenReturn(this.voice);
    when(this.guild.getMemberById("50")).thenReturn(this.guest);
    when(this.guest.getId()).thenReturn("50");
    when(this.guest.getIdLong()).thenReturn(50L);
    when(this.guest.getUser()).thenReturn(mock(User.class));
    when(this.guest.getVoiceState()).thenReturn(this.otherVoice);
  }

  @AfterEach
  void close() {
    this.rooms.close();
  }

  @Test
  void old_staff_is_disabled_and_invalid_config_never_activates_creation() {
    assertThat(Settings.parse("10", new JsonObject()).channelId()).isEmpty();
    assertThat(Settings.parse("10", settings())).isEqualTo(new Settings("10", "20", 5, ""));
    var malformed = settings();
    malformed.getAsJsonObject("voiceRooms").addProperty("userLimit", 100);
    assertThatThrownBy(() -> Settings.parse("10", malformed)).isInstanceOf(IllegalArgumentException.class);
    this.rooms.select("10", settings());
    this.rooms.select("10", malformed);
    assertThat(this.rooms.enabled("10")).isFalse();
  }

  @Test
  void creates_once_moves_owner_and_deletes_only_after_last_exit() throws Exception {
    final var create = this.creation();
    var restriction = override(60L, false, 0, SPEAK);
    when(this.source.getPermissionOverrides()).thenReturn(List.of(restriction));
    when(this.voice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    var move = completed();
    when(this.guild.moveVoiceMember(this.owner, this.room)).thenReturn(move);
    when(move.submit()).thenAnswer(invocation -> {
      when(this.voice.getChannel()).thenReturn((AudioChannelUnion) this.room);
      return CompletableFuture.completedFuture(null);
    });
    this.rooms.select("10", settings());
    var join = this.event(null, this.source);
    this.rooms.onGuildVoiceUpdate(join);
    this.rooms.onGuildVoiceUpdate(join);
    assertThat(this.command(this.owner, "limit", "")).contains("7");
    verify(this.guild).createVoiceChannel("🔊・Комната grnstay", this.category);
    verify(create).setUserlimit(5);
    verify(create).addRolePermissionOverride(60L, 0, SPEAK);
    verify(move).submit();
    assertThat(DiscordRoomState.load(this.file).owned("10", "40")).isEqualTo("30");
    assertThat(this.rooms.channels("10")).containsExactly(new DiscordVoiceRooms.Option("20", "+", "Голосовые каналы", true));
    when(this.room.getMembers()).thenReturn(List.of(this.guest));
    when(this.voice.getChannel()).thenReturn(null);
    this.rooms.onGuildVoiceUpdate(this.event(this.room, null));
    assertThat(this.command(this.owner, "name", "")).contains("владелец");
    verify(this.room, never()).delete();
    when(this.room.getMembers()).thenReturn(List.of());
    var delete = completed();
    when(this.room.delete()).thenReturn(delete);
    this.rooms.onGuildVoiceUpdate(this.event(this.room, null));
    this.rooms.onGuildVoiceUpdate(this.event(this.room, null));
    this.command(this.owner, "limit", "");
    verify(delete).submit();
    verify(this.source, never()).delete();
    assertThat(DiscordRoomState.load(this.file).ids()).isEmpty();
  }

  @Test
  void delayed_gateway_event_does_not_duplicate_a_move_or_delete_the_destination() throws Exception {
    this.creation();
    when(this.voice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    when(this.owner.hasPermission(this.room, Permission.VIEW_CHANNEL, Permission.VOICE_CONNECT)).thenReturn(true);
    var move = completed();
    when(this.guild.moveVoiceMember(this.owner, this.room)).thenReturn(move);
    this.rooms.select("10", settings());
    var join = this.event(null, this.source);
    this.rooms.onGuildVoiceUpdate(join);
    this.rooms.onGuildVoiceUpdate(join);
    this.rooms.maintain();
    this.command(this.owner, "limit", "");
    verify(move).submit();
    verify(this.room, never()).delete();
    assertThat(DiscordRoomState.load(this.file).owned("10", "40")).isEqualTo("30");
  }

  @Test
  void unreadable_registry_fails_closed_and_replies_to_the_owner() throws Exception {
    Files.writeString(this.file, "{");
    this.rooms.select("10", settings());
    assertThat(this.command(this.owner, "name", "")).contains("Не удалось");
    verify(this.manager, never()).setName(anyString());
    verify(this.room, never()).delete();
    verify(this.source, never()).delete();
  }

  @Test
  void failed_move_rolls_back_empty_room_without_deleting_source() {
    this.creation();
    when(this.voice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    var move = completed();
    when(move.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException()));
    when(this.guild.moveVoiceMember(this.owner, this.room)).thenReturn(move);
    var delete = completed();
    when(this.room.delete()).thenReturn(delete);
    this.rooms.select("10", settings());
    this.rooms.onGuildVoiceUpdate(this.event(null, this.source));
    await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
      verify(delete).submit();
      assertThat(DiscordRoomState.load(this.file).ids()).isEmpty();
    });
    verify(this.source, never()).delete();
  }

  @Test
  void missing_permissions_bots_and_stale_joins_do_not_create_channels() throws Exception {
    this.rooms.select("10", settings());
    var join = this.event(null, this.source);
    when(this.voice.getChannel()).thenReturn((AudioChannelUnion) this.room);
    this.rooms.onGuildVoiceUpdate(join);
    this.command(this.owner, "name", "");
    when(this.voice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    when(this.owner.getUser().isBot()).thenReturn(true);
    this.rooms.onGuildVoiceUpdate(join);
    this.command(this.owner, "name", "");
    when(this.owner.getUser().isBot()).thenReturn(false);
    when(this.bot.hasPermission(this.category, Permission.MANAGE_CHANNEL)).thenReturn(false);
    this.rooms.onGuildVoiceUpdate(join);
    this.command(this.owner, "name", "");
    verify(this.guild, never()).createVoiceChannel(anyString(), any());
    assertThat(this.rooms.channels("10").get(0).available()).isFalse();
  }

  @Test
  void restart_recovers_only_recorded_rooms_even_if_creation_disabled() throws Exception {
    new DiscordRoomState().update(this.file, "30", new Room("10", "40", Map.of()));
    var delete = completed();
    when(this.room.delete()).thenReturn(delete);
    this.rooms.maintain();
    await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
      verify(delete).submit();
      assertThat(DiscordRoomState.load(this.file).ids()).isEmpty();
    });
    var check = ArgumentCaptor.forClass(BooleanSupplier.class);
    verify(delete).addCheck(check.capture());
    when(this.room.getMembers()).thenReturn(List.of(this.guest));
    assertThat(check.getValue().getAsBoolean()).isFalse();
    verify(this.source, never()).delete();
  }

  @Test
  void only_present_owner_can_edit_and_kick_only_a_current_room_member() throws Exception {
    this.restore();
    assertThat(this.command(this.guest, "name", "")).contains("владелец");
    verify(this.manager, never()).setName(anyString());
    assertThat(this.command(this.owner, "name", "")).contains("изменено");
    verify(this.manager).setName("Друзья");
    when(this.room.getName()).thenReturn("Друзья");
    assertThat(this.command(this.owner, "limit", "")).contains("7");
    verify(this.manager).setUserLimit(7);
    when(this.room.getUserLimit()).thenReturn(7);
    this.command(this.owner, "kick", "40");
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    this.command(this.owner, "kick", "50");
    verify(this.guild, never()).kickVoiceMember(any());
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.room);
    var kick = completed();
    when(this.guild.kickVoiceMember(this.guest)).thenReturn(kick);
    assertThat(this.command(this.owner, "kick", "50")).contains("отключён");
    var check = ArgumentCaptor.forClass(BooleanSupplier.class);
    verify(kick).addCheck(check.capture());
    assertThat(check.getValue().getAsBoolean()).isTrue();
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    assertThat(check.getValue().getAsBoolean()).isFalse();
  }

  @Test
  void lock_blocks_explicit_grants_and_restores_only_connect_after_restart() throws Exception {
    this.restore();
    var role = override(60L, false, CONNECT | SPEAK, 0);
    when(this.room.getPermissionOverrides()).thenReturn(List.of(role));
    assertThat(this.command(this.owner, "lock", "")).contains("закрыт");
    verify(this.manager).putRolePermissionOverride(10L, 0, CONNECT);
    verify(this.manager).putRolePermissionOverride(60L, SPEAK, CONNECT);
    verify(this.manager).putMemberPermissionOverride(40L, CONNECT, 0);
    verify(this.manager).putMemberPermissionOverride(99L, CONNECT, 0);
    assertThat(this.command(this.owner, "unlock", "")).contains("обновляет");
    assertThat(DiscordRoomState.load(this.file).get("30").beforeLock()).hasSize(4);
    this.rooms.close();
    this.rooms = new DiscordVoiceRooms(() -> this.client, this.file);
    var everyone = override(10L, false, 0, CONNECT);
    var ownerAccess = override(40L, true, CONNECT, 0);
    var botAccess = override(99L, true, CONNECT, 0);
    var modified = override(60L, false, 0, CONNECT | SPEAK);
    when(this.room.getPermissionOverrides()).thenReturn(List.of(everyone, ownerAccess, botAccess, modified));
    this.rooms.select("10", settings());
    assertThat(this.command(this.owner, "unlock", "")).contains("открыт");
    verify(this.manager).putRolePermissionOverride(60L, CONNECT, SPEAK);
    verify(this.manager).removePermissionOverride(10L);
    verify(this.manager).removePermissionOverride(40L);
    verify(this.manager).removePermissionOverride(99L);
    assertThat(DiscordRoomState.load(this.file).get("30").beforeLock()).isEmpty();
  }

  @Test
  void panel_is_optional_and_cannot_reuse_the_voice_lobby_id() {
    var snapshot = settings();
    var config = snapshot.getAsJsonObject("voiceRooms");
    config.addProperty("panelChannelId", "77");
    assertThat(Settings.parse("10", snapshot).panelChannelId()).isEqualTo("77");
    config.addProperty("panelChannelId", "20");
    assertThatThrownBy(() -> Settings.parse("10", snapshot)).isInstanceOf(IllegalArgumentException.class);
    config.addProperty("panelChannelId", "");
    assertThat(Settings.parse("10", snapshot).panelChannelId()).isEmpty();
  }

  @Test
  void disabled_panel_rejects_an_already_queued_action_without_disabling_room_commands() throws Exception {
    this.restore();
    var reply = new CompletableFuture<String>();
    this.rooms.handle(new Request(this.guild, this.owner, "30", "hide", "", 0, "", reply::complete, () -> false));
    assertThat(reply.get(5, TimeUnit.SECONDS)).contains("владелец");
    verify(this.manager, never()).submit();
    assertThat(this.command(this.owner, "name", "")).contains("изменено");
  }

  @Test
  void transferring_control_requires_a_present_guest_and_immediately_revokes_the_previous_owner() throws Exception {
    this.restore();
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    assertThat(this.command(this.owner, "transfer", "50")).contains("Выберите");
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.room);
    assertThat(this.command(this.owner, "transfer", "50")).contains("передано");
    assertThat(DiscordRoomState.load(this.file).get("30").ownerId()).isEqualTo("50");
    assertThat(this.command(this.owner, "name", "")).contains("владелец");
    assertThat(this.command(this.guest, "name", "")).contains("изменено");
    verify(this.manager).setName("Друзья");
  }

  @Test
  void leaving_transfers_ownership_once_and_keeps_the_occupied_room() throws Exception {
    this.restore();
    this.command(this.guest, "name", "");
    when(this.voice.getChannel()).thenReturn(null);
    when(this.room.getMembers()).thenReturn(List.of(this.guest));
    this.rooms.onGuildVoiceUpdate(this.event(this.room, null));
    this.rooms.onGuildVoiceUpdate(this.event(this.room, null));
    assertThat(this.command(this.guest, "name", "")).contains("изменено");
    assertThat(DiscordRoomState.load(this.file).get("30").ownerId()).isEqualTo("50");
    verify(this.room, never()).delete();
  }

  @Test
  void bot_cannot_inherit_the_room_even_after_a_restart() throws Exception {
    new DiscordRoomState().update(this.file, "30", new Room("10", "40", Map.of()));
    when(this.room.getMembers()).thenReturn(List.of(this.guest));
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.room);
    when(this.guest.getUser().isBot()).thenReturn(true);
    this.rooms.select("10", settings());
    assertThat(this.command(this.guest, "name", "")).contains("владелец");
    assertThat(DiscordRoomState.load(this.file).get("30").ownerId()).isEqualTo("40");
    verify(this.room, never()).delete();
  }

  @Test
  void guests_cannot_bypass_lobby_restrictions_and_moderators_cannot_be_removed() throws Exception {
    this.restore();
    assertThat(this.command(this.owner, "allow", "50")).contains("недоступен");
    when(this.guest.hasPermission(Permission.VOICE_MOVE_OTHERS)).thenReturn(true);
    assertThat(this.command(this.owner, "deny", "50")).contains("администрации");
    this.command(this.owner, "kick", "50");
    verify(this.guild, never()).kickVoiceMember(any());
    verify(this.manager, never()).submit();
  }

  @Test
  void personal_denial_prevents_reentry_and_only_disconnects_inside_this_room() throws Exception {
    this.restore();
    var kick = completed();
    when(this.guild.kickVoiceMember(this.guest)).thenReturn(kick);
    assertThat(this.command(this.owner, "deny", "50")).contains("запрещён");
    verify(this.manager).putMemberPermissionOverride(50L, 0, CONNECT);
    verify(kick).submit();
    assertThat(DiscordRoomState.load(this.file).get("30").members().get(50L).granted()).isFalse();
    var check = ArgumentCaptor.forClass(BooleanSupplier.class);
    verify(kick).addCheck(check.capture());
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    assertThat(check.getValue().getAsBoolean()).isFalse();
  }

  @Test
  void cancelled_permission_change_neither_kicks_the_guest_nor_leaves_an_unconfirmed_ban() throws Exception {
    this.restore();
    var cancelled = new CompletableFuture<Void>();
    cancelled.cancel(false);
    when(this.manager.submit()).thenReturn(cancelled);
    assertThat(this.command(this.owner, "deny", "50")).contains("Не удалось");
    verify(this.guild, never()).kickVoiceMember(any());
    var saved = DiscordRoomState.load(this.file).get("30");
    assertThat(saved.members()).isEmpty();
    assertThat(saved.pending()).isNull();
  }

  @Test
  void lost_transfer_reply_does_not_create_a_second_room_before_the_gateway_catches_up() throws Exception {
    this.restore();
    this.loseTransferReply();
    var join = this.guestInLobby();
    this.rooms.onGuildVoiceUpdate(join);
    this.command(this.owner, "limit", "");
    verify(this.guild, never()).createVoiceChannel(anyString(), any());
    verify(this.guild, never()).moveVoiceMember(any(), any());
    var ownerAccess = override(40L, true, 0, CONNECT);
    var guestAccess = override(50L, true, CONNECT, 0);
    when(this.room.getPermissionOverrides()).thenReturn(List.of(ownerAccess, guestAccess));
    when(this.guest.hasPermission(this.room, Permission.VIEW_CHANNEL, Permission.VOICE_CONNECT)).thenReturn(true);
    var move = completed();
    when(this.guild.moveVoiceMember(this.guest, this.room)).thenReturn(move);
    this.rooms.onGuildVoiceUpdate(join);
    this.command(this.owner, "limit", "");
    verify(this.guild, never()).createVoiceChannel(anyString(), any());
    verify(move).submit();
    assertThat(DiscordRoomState.load(this.file).owned("10", "50")).isEqualTo("30");
  }

  @Test
  @SuppressWarnings("unchecked")
  void an_unapplied_transfer_does_not_reserve_the_guest_indefinitely_after_restart() throws Exception {
    this.restore();
    this.loseTransferReply();
    this.rooms.close();
    this.rooms = new DiscordVoiceRooms(() -> this.client, this.file);
    var guestRoom = mock(VoiceChannel.class);
    when(guestRoom.getId()).thenReturn("31");
    var create = (ChannelAction<VoiceChannel>) mock(ChannelAction.class, RETURNS_SELF);
    when(create.submit()).thenReturn(CompletableFuture.completedFuture(guestRoom));
    when(this.guild.createVoiceChannel("🔊・Комната guest", this.category)).thenReturn(create);
    var move = completed();
    when(this.guild.moveVoiceMember(this.guest, guestRoom)).thenReturn(move);
    var join = this.guestInLobby();
    this.rooms.select("10", settings());
    this.rooms.onGuildVoiceUpdate(join);
    this.command(this.owner, "limit", "");
    verify(move).submit();
    var registry = DiscordRoomState.load(this.file);
    assertThat(registry.owned("10", "50")).isEqualTo("31");
    var saved = registry.get("30");
    assertThat(saved.ownerId()).isEqualTo("40");
    assertThat(saved.pending()).isNull();
  }

  @Test
  void channel_moderators_are_protected_even_without_global_move_permissions() throws Exception {
    this.restore();
    when(this.guest.hasPermission(this.room, Permission.VOICE_MOVE_OTHERS)).thenReturn(true);
    this.command(this.owner, "kick", "50");
    assertThat(this.command(this.owner, "deny", "50")).contains("администрации");
    verify(this.guild, never()).kickVoiceMember(any());
    verify(this.manager, never()).submit();
  }

  private void loseTransferReply() throws Exception {
    assertThat(this.command(this.owner, "lock", "")).contains("закрыт");
    var everyone = override(10L, false, 0, CONNECT);
    var ownerAccess = override(40L, true, CONNECT, 0);
    var botAccess = override(99L, true, CONNECT, 0);
    when(this.room.getPermissionOverrides()).thenReturn(List.of(everyone, ownerAccess, botAccess));
    when(this.manager.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException()));
    assertThat(this.command(this.owner, "transfer", "50")).contains("Не удалось");
    assertThat(DiscordRoomState.load(this.file).get("30").pending().next().ownerId()).isEqualTo("50");
  }

  private GuildVoiceUpdateEvent guestInLobby() {
    when(this.guest.getEffectiveName()).thenReturn("guest");
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.source);
    when(this.room.getMembers()).thenReturn(List.of(this.owner));
    var join = this.event(null, this.source);
    when(join.getMember()).thenReturn(this.guest);
    return join;
  }

  private void restore() throws Exception {
    new DiscordRoomState().update(this.file, "30", new Room("10", "40", Map.of()));
    when(this.room.getMembers()).thenReturn(List.of(this.owner, this.guest));
    when(this.voice.getChannel()).thenReturn((AudioChannelUnion) this.room);
    when(this.otherVoice.getChannel()).thenReturn((AudioChannelUnion) this.room);
    this.rooms.select("10", settings());
  }

  private GuildVoiceUpdateEvent event(VoiceChannel from, VoiceChannel to) {
    var event = mock(GuildVoiceUpdateEvent.class);
    when(event.getGuild()).thenReturn(this.guild);
    when(event.getMember()).thenReturn(this.owner);
    when(event.getChannelLeft()).thenReturn((AudioChannelUnion) from);
    when(event.getChannelJoined()).thenReturn((AudioChannelUnion) to);
    return event;
  }

  private String command(Member actor, String action, String target) throws Exception {
    var reply = new CompletableFuture<String>();
    this.rooms.handle(new Request(this.guild, actor, "30", action, "Друзья", 7, target, reply::complete));
    return reply.get(5, TimeUnit.SECONDS);
  }

  @SuppressWarnings("unchecked")
  private ChannelAction<VoiceChannel> creation() {
    var action = (ChannelAction<VoiceChannel>) mock(ChannelAction.class, RETURNS_SELF);
    when(action.submit()).thenReturn(CompletableFuture.completedFuture(this.room));
    when(this.guild.createVoiceChannel("🔊・Комната grnstay", this.category)).thenReturn(action);
    return action;
  }

  private static PermissionOverride override(long id, boolean member, long allow, long deny) {
    var override = mock(PermissionOverride.class);
    when(override.getIdLong()).thenReturn(id);
    when(override.isMemberOverride()).thenReturn(member);
    when(override.getAllowedRaw()).thenReturn(allow);
    when(override.getDeniedRaw()).thenReturn(deny);
    return override;
  }

  @SuppressWarnings("unchecked")
  private static AuditableRestAction<Void> completed() {
    var action = (AuditableRestAction<Void>) mock(AuditableRestAction.class, RETURNS_SELF);
    when(action.submit()).thenReturn(CompletableFuture.completedFuture(null));
    return action;
  }

  private static JsonObject settings() {
    return JsonParser.parseString(CONFIG).getAsJsonObject();
  }
}
