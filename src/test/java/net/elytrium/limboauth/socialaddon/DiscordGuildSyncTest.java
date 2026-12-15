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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.elytrium.limboauth.socialaddon.DiscordSnapshot.Assignment;
import net.elytrium.limboauth.socialaddon.DiscordSnapshot.Link;
import net.elytrium.limboauth.socialaddon.DiscordState.Managed;
import net.elytrium.limboauth.socialaddon.DiscordState.Rename;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DiscordGuildSyncTest {

  private static final String USER_ID = "1234567890123456789";
  private static final Map<String, Link> LINKS = Map.of(USER_ID, new Link(USER_ID, "player"));
  private static final String VALID = """
      {"guildId":"10","version":5,"roleIds":["20","30"],
       "members":[{"discordId":"1234567890123456789","roleIds":["20"],"nickname":"Player"}]}
      """;

  @Test
  void incomplete_responses_and_confused_accounts_cannot_revoke_roles() {
    var snapshot = DiscordSnapshot.parse(json(VALID), LINKS);
    assertThat(snapshot.members().get(USER_ID).roleIds()).containsExactly("20");
    assertThat(snapshot.privilegeRoleIds()).isEmpty();
    for (String invalid : List.of("{}", VALID.replace("\"20\",\"30\"", "\"30\""), VALID.replace(USER_ID, "8"),
        VALID.replace("Player", "Other"), VALID.replace("\"10\"", "\"20\""), VALID.replace("5,\"roleIds", "-1,\"roleIds"))) {
      assertThatThrownBy(() -> DiscordSnapshot.parse(json(invalid), LINKS)).isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> DiscordSnapshot.parse(json(VALID), Map.of())).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void nickname_restore_survives_restart_and_never_undoes_a_manual_change(@TempDir Path directory) throws Exception {
    var file = directory.resolve("state.json");
    var state = DiscordState.load(file);
    state.accept(DiscordSnapshot.parse(json(VALID), LINKS));
    var requested = Rename.plan(null, "Old", "Player");
    state.members("10").put(USER_ID, new Managed(Set.of("20"), requested.before()));
    state.save(file);
    var restored = DiscordState.load(file);
    var saved = restored.members("10").get(USER_ID);
    assertThat(saved.roles()).containsExactly("20");
    assertThat(Rename.plan(saved.nickname(), "Old", "Player").change()).isEqualTo("Player");
    assertThat(Rename.plan(saved.nickname(), "Player", "").change()).isEqualTo("Old");
    var manual = Rename.plan(saved.nickname(), "Manual", "Player");
    assertThat(manual.change()).isNull();
    assertThat(Rename.plan(manual.after(), "Manual", "Renamed").change()).isNull();
    assertThat(Rename.plan(manual.after(), "Manual", "").after()).isNull();
    var stale = new DiscordSnapshot("10", 4, Set.of(), Set.of(), Map.of());
    assertThatThrownBy(() -> restored.accept(stale)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void clear_nickname_after_opt_out_if_there_was_no_previous_nickname() {
    var saved = Rename.plan(null, "", "Player").after();
    assertThat(Rename.plan(saved, "Player", "").change()).isEmpty();
    assertThat(Rename.plan(saved, "Manual", "").change()).isNull();
    assertThat(Rename.plan(null, "Original", "").change()).isNull();
  }

  @Test
  void validates_privilege_role_ids_before_sync() {
    var body = json(VALID);
    body.add("privilegeRoleIds", JsonParser.parseString("[\"20\"]"));
    assertThat(DiscordSnapshot.parse(body, LINKS).privilegeRoleIds()).containsExactly("20");
    for (String invalid : List.of("[\"40\"]", "[\"20\",\"20\"]", "[20]", "null")) {
      body.add("privilegeRoleIds", JsonParser.parseString(invalid));
      assertThatThrownBy(() -> DiscordSnapshot.parse(body, LINKS)).isInstanceOf(IllegalArgumentException.class);
    }
  }

  @Test
  void privilege_rules_never_bypass_hierarchy_bot_permissions_or_managed_roles() {
    var role = role("20");
    var guild = guildWithPlayer(role);
    var bot = guild.getSelfMember();
    when(guild.getRoles()).thenReturn(List.of(role));
    assertThat(DiscordAssignments.assignable(bot, role, true)).isFalse();
    assertThat(DiscordAssignments.roles(guild).get(0).privilegeOnly()).isFalse();
    when(bot.canInteract(role)).thenReturn(true);
    when(role.getPermissionsRaw()).thenReturn(1L << 43);
    assertThat(DiscordAssignments.assignable(bot, role, false)).isTrue();
    assertThat(DiscordAssignments.roles(guild).get(0).assignable()).isTrue();
    when(role.isManaged()).thenReturn(true);
    assertThat(DiscordAssignments.assignable(bot, role, true)).isFalse();
    when(role.isManaged()).thenReturn(false);
    when(role.isPublicRole()).thenReturn(true);
    assertThat(DiscordAssignments.assignable(bot, role, true)).isFalse();
    when(role.isPublicRole()).thenReturn(false);
    when(bot.hasPermission(Permission.MANAGE_ROLES)).thenReturn(false);
    assertThat(DiscordAssignments.assignable(bot, role, true)).isFalse();
  }

  @Test
  void staff_permissions_require_a_privilege_rule() {
    var role = role("20");
    var guild = guildWithPlayer(role);
    var bot = guild.getSelfMember();
    when(bot.canInteract(role)).thenReturn(true);
    when(guild.getRoles()).thenReturn(List.of(role));
    for (var permission : List.of(Permission.ADMINISTRATOR, Permission.MANAGE_ROLES, Permission.MANAGE_SERVER, Permission.MODERATE_MEMBERS,
        Permission.KICK_MEMBERS, Permission.BAN_MEMBERS, Permission.MESSAGE_MANAGE, Permission.NICKNAME_MANAGE)) {
      when(role.getPermissionsRaw()).thenReturn(permission.getRawValue());
      assertThat(DiscordAssignments.assignable(bot, role, false)).isFalse();
      assertThat(DiscordAssignments.assignable(bot, role, true)).isTrue();
      var option = DiscordAssignments.roles(guild).get(0);
      assertThat(option.assignable()).isFalse();
      assertThat(option.privilegeOnly()).isTrue();
    }
  }

  @Test
  void grants_staff_roles_only_by_privilege_and_revokes_bot_grants_when_the_rule_changes() {
    var admin = role("20");
    var guild = guildWithPlayer(admin);
    var user = guild.getMemberById(USER_ID);
    when(guild.getSelfMember().canInteract(admin)).thenReturn(true);
    when(admin.getPermissionsRaw()).thenReturn(Permission.ADMINISTRATOR.getRawValue());
    var body = json(VALID);
    body.getAsJsonArray("members").get(0).getAsJsonObject().addProperty("nickname", "");
    var tracked = new HashMap<String, Managed>();
    assertThat(DiscordAssignments.prepare(guild, tracked, DiscordSnapshot.parse(body, LINKS))).isEmpty();
    assertThat(tracked).isEmpty();
    body.add("privilegeRoleIds", JsonParser.parseString("[\"20\"]"));
    var snapshot = DiscordSnapshot.parse(body, LINKS);
    var request = completed();
    when(guild.addRoleToMember(user, admin)).thenReturn(request);
    var grant = DiscordAssignments.prepare(guild, tracked, snapshot).get(0);
    assertThat(grant.apply(() -> true)).isTrue();
    grant.commit(tracked);
    verify(guild).addRoleToMember(user, admin);
    when(user.getRoles()).thenReturn(List.of(admin));
    assertThat(DiscordAssignments.prepare(guild, tracked, snapshot)).isEmpty();
    body.add("privilegeRoleIds", JsonParser.parseString("[]"));
    var hours = DiscordSnapshot.parse(body, LINKS);
    when(guild.removeRoleFromMember(user, admin)).thenReturn(request);
    var revoke = DiscordAssignments.prepare(guild, tracked, hours).get(0);
    assertThat(revoke.apply(() -> true)).isTrue();
    revoke.commit(tracked);
    verify(guild).removeRoleFromMember(user, admin);
    assertThat(tracked).isEmpty();
    assertThat(DiscordAssignments.prepare(guild, tracked, hours)).isEmpty();
    assertThat(tracked).isEmpty();
  }

  @Test
  void rechecks_role_permissions_before_a_non_privilege_grant() {
    var role = role("20");
    var guild = guildWithPlayer(role);
    when(guild.getSelfMember().canInteract(role)).thenReturn(true);
    var snapshot = new DiscordSnapshot("10", 1, Set.of("20"), Set.of(), Map.of(USER_ID, new Assignment(Set.of("20"), "")));
    var change = DiscordAssignments.prepare(guild, new HashMap<>(), snapshot).get(0);
    when(role.getPermissionsRaw()).thenReturn(Permission.ADMINISTRATOR.getRawValue());
    assertThat(change.apply(() -> true)).isFalse();
    var user = guild.getMemberById(USER_ID);
    verify(guild, never()).addRoleToMember(user, role);
  }

  @Test
  void never_claims_or_revokes_a_role_granted_manually_before_sync() {
    var guild = mock(Guild.class);
    var user = mock(Member.class);
    var manual = role("20");
    when(guild.getId()).thenReturn("10");
    when(guild.getMemberById(USER_ID)).thenReturn(user);
    when(user.getId()).thenReturn(USER_ID);
    when(user.getUser()).thenReturn(mock(User.class));
    when(user.getRoles()).thenReturn(List.of(manual));
    var tracked = new HashMap<String, Managed>();
    var configured = Set.of("20");
    var entitled = new DiscordSnapshot("10", 1, configured, Set.of(), Map.of(USER_ID, new Assignment(configured, "")));
    var expired = new DiscordSnapshot("10", 2, configured, Set.of(), Map.of(USER_ID, new Assignment(Set.of(), "")));
    assertThat(DiscordAssignments.prepare(guild, tracked, entitled)).isEmpty();
    assertThat(tracked).isEmpty();
    assertThat(DiscordAssignments.prepare(guild, tracked, expired)).isEmpty();
    assertThat(tracked).isEmpty();
    verify(guild, never()).removeRoleFromMember(user, manual);
  }

  @Test
  void blocked_grants_do_not_claim_later_manual_assignments() {
    var vip = role("20");
    var guild = guildWithPlayer(vip);
    var user = guild.getMemberById(USER_ID);
    var tracked = new HashMap<String, Managed>();
    var configured = Set.of("20");
    var entitled = new DiscordSnapshot("10", 1, configured, Set.of(), Map.of(USER_ID, new Assignment(configured, "")));
    assertThat(DiscordAssignments.prepare(guild, tracked, entitled)).isEmpty();
    verify(guild, never()).addRoleToMember(user, vip);
    when(user.getRoles()).thenReturn(List.of(vip));
    when(guild.getSelfMember().canInteract(vip)).thenReturn(true);
    var expired = new DiscordSnapshot("10", 2, Set.of(), Set.of(), Map.of());
    assertThat(DiscordAssignments.prepare(guild, tracked, expired)).isEmpty();
    assertThat(tracked).isEmpty();
  }

  @Test
  void unlink_after_restart_revokes_the_grant_and_clears_the_nickname(@TempDir Path directory) throws Exception {
    var vip = role("20");
    var guild = guildWithPlayer(vip);
    var bot = guild.getSelfMember();
    var user = guild.getMemberById(USER_ID);
    when(bot.canInteract(vip)).thenReturn(true);
    when(bot.canInteract(user)).thenReturn(true);
    when(bot.hasPermission(Permission.NICKNAME_MANAGE)).thenReturn(true);
    var request = completed();
    when(guild.addRoleToMember(user, vip)).thenReturn(request);
    when(guild.modifyNickname(user, "Player")).thenReturn(request);
    var file = directory.resolve("state.json");
    var state = DiscordState.load(file);
    var linked = DiscordSnapshot.parse(json(VALID), LINKS);
    state.accept(linked);
    var grant = DiscordAssignments.prepare(guild, state.members("10"), linked).get(0);
    assertThat(grant.apply(() -> true)).isTrue();
    grant.commit(state.members("10"));
    verify(guild).addRoleToMember(user, vip);
    verify(guild).modifyNickname(user, "Player");
    state.save(file);
    when(user.getRoles()).thenReturn(List.of(vip));
    when(user.getNickname()).thenReturn("Player");
    when(guild.removeRoleFromMember(user, vip)).thenReturn(request);
    when(guild.modifyNickname(user, null)).thenReturn(request);
    var restored = DiscordState.load(file);
    var unlinked = new DiscordSnapshot("10", 6, Set.of("20"), Set.of(), Map.of());
    restored.accept(unlinked);
    var revoke = DiscordAssignments.prepare(guild, restored.members("10"), unlinked).get(0);
    assertThat(revoke.apply(() -> true)).isTrue();
    revoke.commit(restored.members("10"));
    verify(guild).removeRoleFromMember(user, vip);
    verify(guild).modifyNickname(user, null);
    assertThat(restored.members("10")).isEmpty();
  }

  @Test
  void changes_only_selected_roles_and_restores_the_original_nickname_in_the_previous_guild() {
    var guild = mock(Guild.class);
    var bot = mock(Member.class);
    var user = mock(Member.class);
    var vip = role("20");
    var staff = role("40");
    when(guild.getId()).thenReturn("10");
    when(guild.getSelfMember()).thenReturn(bot);
    when(bot.getGuild()).thenReturn(guild);
    when(guild.getMemberById(USER_ID)).thenReturn(user);
    when(guild.getRoleById("20")).thenReturn(vip);
    when(user.getId()).thenReturn(USER_ID);
    when(user.getUser()).thenReturn(mock(User.class));
    when(user.getGuild()).thenReturn(guild);
    when(user.getRoles()).thenReturn(List.of(staff, vip));
    when(user.getNickname()).thenReturn("Player");
    when(bot.canInteract(user)).thenReturn(true);
    when(bot.canInteract(vip)).thenReturn(true);
    when(bot.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
    when(bot.hasPermission(Permission.NICKNAME_MANAGE)).thenReturn(true);
    var request = completed();
    when(guild.removeRoleFromMember(user, vip)).thenReturn(request);
    when(guild.modifyNickname(user, "Before")).thenReturn(request);
    var stored = new HashMap<String, Managed>();
    stored.put(USER_ID, new Managed(Set.of("20"), Rename.plan(null, "Before", "Player").after()));
    var snapshot = new DiscordSnapshot("11", 6, Set.of("30"), Set.of(), Map.of(USER_ID, new Assignment(Set.of("30"), "Player")));
    var change = DiscordAssignments.prepare(guild, stored, snapshot).get(0);
    assertThat(change.apply(() -> false)).isFalse();
    verify(guild, never()).removeRoleFromMember(user, vip);
    assertThat(change.apply(() -> true)).isTrue();
    verify(guild).removeRoleFromMember(user, vip);
    verify(guild).modifyNickname(user, "Before");
    verify(guild, never()).removeRoleFromMember(user, staff);
    change.commit(stored);
    assertThat(stored).isEmpty();
  }

  @Test
  void profile_uses_the_public_link_and_optional_skin_head() {
    var profile = json("""
        {"title":"Player","details":"VIP+\\n100 ч","url":"https://islandia.su/u/Player","image":"https://islandia.su/avatar.png"}
        """);
    var result = DiscordProfiles.embed(profile);
    assertThat(result.getTitle()).isEqualTo("Player");
    assertThat(result.getDescription()).isEqualTo("VIP+\n100 ч");
    assertThat(result.getUrl()).isEqualTo("https://islandia.su/u/Player");
    assertThat(result.getThumbnail().getUrl()).isEqualTo("https://islandia.su/avatar.png");
  }

  private static Guild guildWithPlayer(Role vip) {
    var guild = mock(Guild.class);
    var bot = mock(Member.class);
    var user = mock(Member.class);
    when(guild.getId()).thenReturn("10");
    when(guild.getSelfMember()).thenReturn(bot);
    when(guild.getMemberById(USER_ID)).thenReturn(user);
    when(guild.getRoleById("20")).thenReturn(vip);
    when(bot.getGuild()).thenReturn(guild);
    when(bot.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
    when(user.getId()).thenReturn(USER_ID);
    when(user.getUser()).thenReturn(mock(User.class));
    when(user.getGuild()).thenReturn(guild);
    return guild;
  }

  private static Role role(String id) {
    var role = mock(Role.class);
    when(role.getId()).thenReturn(id);
    return role;
  }

  @SuppressWarnings("unchecked")
  private static AuditableRestAction<Void> completed() {
    var action = (AuditableRestAction<Void>) mock(AuditableRestAction.class);
    when(action.timeout(12, TimeUnit.SECONDS)).thenReturn(action);
    when(action.submit()).thenReturn(CompletableFuture.completedFuture(null));
    return action;
  }

  private static JsonObject json(String value) {
    return JsonParser.parseString(value).getAsJsonObject();
  }
}
