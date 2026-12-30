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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.managers.channel.concrete.VoiceChannelManager;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.Room;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class DiscordRoomAccessTest {

  private static final long VIEW = Permission.VIEW_CHANNEL.getRawValue();
  private static final long CONNECT = Permission.VOICE_CONNECT.getRawValue();
  private static final long SPEAK = Permission.VOICE_SPEAK.getRawValue();
  private static final long EVERYONE = 10L;
  private static final long OWNER = 40L;
  private static final long GUEST = 50L;
  private static final long ROLE = 60L;
  private static final long BOT = 99L;

  private final VoiceChannel channel = mock(VoiceChannel.class);
  private final Map<Long, PermissionOverride> overrides = new HashMap<>();
  private Room room = new Room("10", "40", Map.of());

  @BeforeEach
  void prepare() {
    var guild = mock(Guild.class);
    var bot = mock(Member.class);
    when(this.channel.getGuild()).thenReturn(guild);
    when(guild.getIdLong()).thenReturn(EVERYONE);
    when(guild.getSelfMember()).thenReturn(bot);
    when(bot.getIdLong()).thenReturn(BOT);
    when(this.channel.getPermissionOverrides()).thenAnswer(call -> List.copyOf(this.overrides.values()));
    var manager = mock(VoiceChannelManager.class, RETURNS_SELF);
    when(this.channel.getManager()).thenReturn(manager);
    when(manager.putMemberPermissionOverride(anyLong(), anyLong(), anyLong())).thenAnswer(call -> {
      this.put(call.getArgument(0), true, call.getArgument(1), call.getArgument(2));
      return manager;
    });
    when(manager.putRolePermissionOverride(anyLong(), anyLong(), anyLong())).thenAnswer(call -> {
      this.put(call.getArgument(0), false, call.getArgument(1), call.getArgument(2));
      return manager;
    });
    when(manager.removePermissionOverride(anyLong())).thenAnswer(call -> {
      this.overrides.remove((Long) call.getArgument(0));
      return manager;
    });
  }

  @Test
  void toggles_follow_the_rooms_saved_state_and_leave_other_permissions_intact(@TempDir Path directory) throws IOException {
    this.put(ROLE, false, CONNECT | SPEAK, 0);
    this.apply("entry", 0);
    this.check(EVERYONE, 0, CONNECT);
    this.apply("visibility", 0);
    this.check(EVERYONE, 0, CONNECT | VIEW);
    this.room = this.persist(this.room, directory);
    this.apply("entry", 0);
    this.check(EVERYONE, 0, VIEW);
    this.check(ROLE, CONNECT | SPEAK, 0);
    this.apply("visibility", 0);
    assertThat(this.overrides).containsOnlyKeys(ROLE);
    this.apply("lock", 0);
    this.apply("entry", 0);
    assertThat(this.overrides).containsOnlyKeys(ROLE);
  }

  @Test
  void restores_legacy_locks_independently_of_visibility(@TempDir Path directory) throws IOException {
    var file = directory.resolve("rooms.json");
    Files.writeString(file, """
        {"rooms":{"30":{"guildId":"10","ownerId":"40","beforeLock":{
          "10":{"member":false,"allowed":false,"denied":false},
          "40":{"member":true,"allowed":false,"denied":false},
          "99":{"member":true,"allowed":false,"denied":false}}}}}
        """);
    this.room = DiscordRoomState.load(file).get("30");
    this.put(EVERYONE, false, 0, CONNECT);
    this.put(OWNER, true, CONNECT, 0);
    this.put(BOT, true, CONNECT, 0);
    this.apply("hide", 0);
    this.apply("unlock", 0);
    this.check(EVERYONE, 0, VIEW);
    this.check(BOT, VIEW, 0);
    this.check(OWNER, VIEW, 0);
    this.apply("show", 0);
    assertThat(this.overrides).isEmpty();
  }

  @Test
  void respects_existing_role_denials_and_preserves_a_moderators_intervening_edit() {
    this.put(ROLE, false, CONNECT | VIEW, SPEAK);
    this.put(GUEST, true, 0, CONNECT);
    this.apply("lock", 0);
    this.apply("hide", 0);
    this.check(ROLE, 0, VIEW | CONNECT | SPEAK);
    this.put(ROLE, false, SPEAK, CONNECT);
    this.apply("show", 0);
    this.apply("unlock", 0);
    this.check(ROLE, SPEAK | CONNECT, 0);
    this.check(GUEST, 0, CONNECT);
    assertThat(this.overrides).containsOnlyKeys(ROLE, GUEST);
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "allow", GUEST).change()).isNull();
  }

  @Test
  void invitations_survive_hiding_locking_and_restarts_but_a_ban_wins_over_opening(@TempDir Path directory) throws IOException {
    this.put(GUEST, true, SPEAK, 0);
    this.apply("allow", GUEST);
    this.apply("hide", 0);
    this.apply("lock", 0);
    this.check(GUEST, VIEW | CONNECT | SPEAK, 0);
    this.room = this.persist(this.room, directory);
    this.apply("deny", GUEST);
    this.check(GUEST, SPEAK, CONNECT);
    this.apply("show", 0);
    this.apply("unlock", 0);
    this.check(GUEST, SPEAK, CONNECT);
    this.apply("allow", GUEST);
    this.check(GUEST, VIEW | CONNECT | SPEAK, 0);
  }

  @Test
  void revoking_an_invite_after_a_moderator_bans_entry_removes_only_the_extra_visibility(@TempDir Path directory) throws IOException {
    this.apply("hide", 0);
    this.apply("allow", GUEST);
    this.put(GUEST, true, VIEW | SPEAK, CONNECT);
    this.apply("deny", GUEST);
    this.check(GUEST, SPEAK, CONNECT);
    assertThat(this.room.members().get(GUEST).granted()).isFalse();
    this.room = this.persist(this.room, directory);
    this.apply("deny", GUEST);
    this.apply("show", 0);
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "allow", GUEST).change()).isNull();
    this.check(GUEST, SPEAK, CONNECT);
    this.put(GUEST, true, SPEAK, 0);
    this.apply("allow", GUEST);
    this.check(GUEST, SPEAK | CONNECT | VIEW, 0);
  }

  @Test
  void granting_and_revoking_in_a_hidden_room_restores_only_the_original_view_grant() {
    this.put(GUEST, true, VIEW | CONNECT, SPEAK);
    this.apply("lock", 0);
    this.apply("hide", 0);
    this.apply("allow", GUEST);
    this.check(GUEST, VIEW | CONNECT, SPEAK);
    this.apply("deny", GUEST);
    this.check(GUEST, 0, VIEW | CONNECT | SPEAK);
    this.apply("unlock", 0);
    this.apply("show", 0);
    this.check(GUEST, VIEW, CONNECT | SPEAK);
  }

  @Test
  void moving_ownership_changes_both_exemptions_and_preserves_open_room_permissions() {
    this.put(OWNER, true, SPEAK, 0);
    this.put(GUEST, true, 0, SPEAK);
    this.apply("lock", 0);
    this.apply("hide", 0);
    this.apply("transfer", GUEST);
    assertThat(this.room.ownerId()).isEqualTo("50");
    this.check(OWNER, SPEAK, VIEW | CONNECT);
    this.check(GUEST, VIEW | CONNECT, SPEAK);
    this.check(BOT, VIEW | CONNECT, 0);
    this.check(EVERYONE, 0, VIEW | CONNECT);
    this.apply("unlock", 0);
    this.apply("show", 0);
    this.check(OWNER, SPEAK, 0);
    this.check(GUEST, 0, SPEAK);
    var transfer = DiscordRoomAccess.plan(this.channel, this.room, "transfer", OWNER);
    assertThat(transfer.change()).isNull();
    assertThat(transfer.next().ownerId()).isEqualTo("40");
  }

  @Test
  void recovery_keeps_the_old_owner_until_discord_applies_the_edit(@TempDir Path directory) throws IOException {
    this.apply("hide", 0);
    var transfer = DiscordRoomAccess.plan(this.channel, this.room, "transfer", GUEST);
    var pending = this.persist(transfer.prepared(), directory);
    assertThat(pending.ownerId()).isEqualTo("40");
    assertThat(pending.withoutPending()).isEqualTo(this.room);
    assertThat(this.room.withoutPending()).isSameAs(this.room);
    assertThat(DiscordRoomAccess.recover(this.channel, pending)).isSameAs(pending);
    assertThat(transfer.matches(this.channel)).isFalse();
    transfer.change();
    assertThat(DiscordRoomAccess.recover(this.channel, pending)).isEqualTo(transfer.next());
    assertThat(transfer.matches(this.channel)).isTrue();
  }

  @Test
  void aborts_a_queued_override_update_if_a_moderator_edits_another_row() {
    var manager = mock(VoiceChannelManager.class, RETURNS_SELF);
    when(this.channel.getManager()).thenReturn(manager);
    DiscordRoomAccess.plan(this.channel, this.room, "allow", GUEST).change();
    var check = ArgumentCaptor.forClass(BooleanSupplier.class);
    verify(manager).addCheck(check.capture());
    assertThat(check.getValue().getAsBoolean()).isTrue();
    this.put(ROLE, false, 0, SPEAK);
    assertThat(check.getValue().getAsBoolean()).isFalse();
    assertThat(this.overrides).containsOnlyKeys(ROLE);
  }

  @Test
  void ownership_transfer_preserves_a_moderators_denial_for_the_previous_owner() {
    this.apply("lock", 0);
    this.put(OWNER, true, 0, CONNECT);
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "lock", 0).message()).contains("изменились");
    this.apply("transfer", GUEST);
    this.apply("unlock", 0);
    this.check(OWNER, 0, CONNECT);
    assertThat(this.overrides).containsOnlyKeys(OWNER);
  }

  @Test
  void does_not_grant_control_to_banned_members_or_mutate_a_role_bot_or_owner() {
    this.put(ROLE, false, 0, SPEAK);
    this.apply("deny", GUEST);
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "transfer", GUEST).next()).isEqualTo(this.room);
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "allow", ROLE).change()).isNull();
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "allow", EVERYONE).change()).isNull();
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "deny", OWNER).change()).isNull();
    assertThat(DiscordRoomAccess.plan(this.channel, this.room, "deny", BOT).change()).isNull();
  }

  private Room persist(Room value, Path directory) throws IOException {
    var file = directory.resolve("rooms.json");
    new DiscordRoomState().update(file, "30", value);
    return DiscordRoomState.load(file).get("30");
  }

  private void apply(String action, long target) {
    var plan = DiscordRoomAccess.plan(this.channel, this.room, action, target);
    plan.change();
    assertThat(plan.matches(this.channel)).isTrue();
    this.room = plan.next();
  }

  private void put(long id, boolean member, long allow, long deny) {
    var override = mock(PermissionOverride.class);
    when(override.getIdLong()).thenReturn(id);
    when(override.isMemberOverride()).thenReturn(member);
    when(override.getAllowedRaw()).thenReturn(allow);
    when(override.getDeniedRaw()).thenReturn(deny);
    this.overrides.put(id, override);
  }

  private void check(long id, long allow, long deny) {
    var override = this.overrides.get(id);
    assertThat(override).isNotNull();
    assertThat(override.getAllowedRaw()).isEqualTo(allow);
    assertThat(override.getDeniedRaw()).isEqualTo(deny);
  }
}
