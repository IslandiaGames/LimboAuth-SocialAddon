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
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.PermissionOverride;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.attribute.IPermissionContainer;
import net.dv8tion.jda.api.entities.channel.middleman.GuildChannel;
import net.dv8tion.jda.api.managers.RoleManager;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.RoleAction;
import net.elytrium.limboauth.socialaddon.DiscordRoleCatalog.Progress;
import net.elytrium.limboauth.socialaddon.DiscordSnapshot.Assignment;
import net.elytrium.limboauth.socialaddon.DiscordState.Managed;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class DiscordRoleCatalogTest {

  private static final String KEY = "duels.sumo:1";
  private static final String NAME = "🥇 Чемпион Sumo";
  private static final String ITEM = """
      {"key":"duels.sumo:1","name":"🥇 Чемпион Sumo","memberIds":["50"]}
      """;
  private static final DiscordSnapshot SNAPSHOT = new DiscordSnapshot("10", 4L, Set.of(), Set.of(), Map.of("50", new Assignment(Set.of(), "")));
  private final Guild guild = mock(Guild.class);
  private final Member user = mock(Member.class);
  private final Member bot = mock(Member.class);
  private final Role award = mock(Role.class);
  private final DiscordState state = new DiscordState();
  private Path file;

  @BeforeEach
  void setup(@TempDir Path directory) {
    this.file = directory.resolve("state.json");
    this.state.accept(SNAPSHOT);
    when(this.guild.getId()).thenReturn("10");
    when(this.guild.getSelfMember()).thenReturn(this.bot);
    when(this.guild.isLoaded()).thenReturn(true);
    when(this.bot.hasPermission(Permission.MANAGE_ROLES)).thenReturn(true);
    when(this.bot.getGuild()).thenReturn(this.guild);
    when(this.bot.canInteract(this.award)).thenReturn(true);
    when(this.user.getGuild()).thenReturn(this.guild);
    when(this.user.getId()).thenReturn("50");
    when(this.user.getUser()).thenReturn(mock(User.class));
    when(this.guild.getMemberById("50")).thenReturn(this.user);
    when(this.award.getId()).thenReturn("30");
    when(this.award.getName()).thenReturn(NAME);
    when(this.award.getPosition()).thenReturn(12);
  }

  @Test
  void validates_every_role_and_member_before_reconciling() {
    for (String invalid : List.of("null", ITEM + "," + ITEM, ITEM.replace("50", "51"), ITEM.replace("50", "50\",\"50"),
        ITEM.replace(NAME, " "), ITEM.replace(KEY, "bad key"), ITEM.replace(NAME, "a".repeat(101)), ITEM.replace("memberIds", "oops"))) {
      assertThatThrownBy(() -> parse(invalid)).isInstanceOf(RuntimeException.class);
    }
    assertThat(parse("").available()).isTrue();
    for (String unavailable : List.of("{}", "{\"topRoles\":null}")) {
      assertThat(DiscordTopRoles.parse(JsonParser.parseString(unavailable).getAsJsonObject(), Set.of())).isEqualTo(DiscordTopRoles.UNAVAILABLE);
    }
  }

  @Test
  void accepts_legacy_state_and_rejects_ambiguous_ownership() throws Exception {
    Files.writeString(this.file, """
        {"version":4,"guilds":{"10":{"50":{"roles":["70"]}}}}
        """);
    var legacy = DiscordState.load(this.file);
    assertThat(legacy.topRoles("10")).isEmpty();
    assertThat(legacy.members("10").get("50").roles()).containsExactly("70");
    Files.writeString(this.file, """
        {"version":4,"guilds":{"10":{}},"topRoles":{"10":{"30":"duplicate","40":"duplicate"}}}
        """);
    assertThatThrownBy(() -> DiscordState.load(this.file)).isInstanceOf(IOException.class);
  }

  @Test
  void creates_a_permissionless_role_once_and_tracks_it_before_granting() throws Exception {
    var create = this.creation();
    var desired = parse(ITEM);
    assertThat(this.sync(desired)).isEqualTo(Progress.DONE);
    verify(create).setName(NAME);
    verify(create).setColor(0);
    verify(create).setPermissions(0L);
    verify(create).setHoisted(false);
    verify(create).setMentionable(false);
    var restored = DiscordState.load(this.file);
    assertThat(restored.topRoles("10")).containsExactlyEntriesOf(Map.of("30", KEY));
    assertThat(restored.topRoles("11")).isEmpty();
    this.publishRole();
    assertThat(DiscordRoleCatalog.reconcile(this.guild, desired, restored, this.file, () -> true)).isEqualTo(Progress.DONE);
    verify(this.guild).createRole();
    var option = DiscordAssignments.roles(this.guild, restored.topRoles("10")).get(0);
    assertThat(option).isEqualTo(new DiscordAssignments.Option("30", NAME, false, false, 12, KEY));
    var grants = desired.grants(restored.topRoles("10"));
    var members = restored.members("10");
    var change = DiscordAssignments.prepare(this.guild, members, SNAPSHOT, grants).get(0);
    var action = completed();
    when(this.guild.addRoleToMember(this.user, this.award)).thenReturn(action);
    assertThat(change.apply(() -> true)).isTrue();
    change.commit(members);
    assertThat(members.get("50").roles()).containsExactly("30");
    when(this.user.getRoles()).thenReturn(List.of(this.award));
    assertThat(DiscordAssignments.prepare(this.guild, members, SNAPSHOT, grants)).isEmpty();
    var expired = parse(ITEM.replace("\"50\"", "")).grants(restored.topRoles("10"));
    var remove = DiscordAssignments.prepare(this.guild, members, SNAPSHOT, expired).get(0);
    assertThat(remove.remove()).containsExactly("30");
  }

  @Test
  void protects_manual_names_and_rechecks_capacity_at_dispatch() throws Exception {
    when(this.guild.getRolesByName(NAME, true)).thenReturn(List.of(this.award));
    assertThat(this.sync(parse(ITEM))).isEqualTo(Progress.BLOCKED);
    assertThat(this.state.topRoles("10")).isEmpty();
    verify(this.guild, never()).createRole();
    verify(this.award, never()).getManager();
    verify(this.award, never()).delete();
    when(this.guild.getRolesByName(NAME, true)).thenReturn(List.of());
    when(this.guild.getRoles()).thenReturn(Collections.nCopies(230, this.award));
    this.sync(parse(ITEM));
    verify(this.guild, never()).createRole();
    when(this.guild.getRoles()).thenReturn(Collections.nCopies(229, this.award));
    var create = this.creation();
    this.sync(parse(ITEM + "," + ITEM.replace(KEY, "duels.sumo:10").replace(NAME, "🏆 Элита Sumo")));
    verify(this.guild).createRole();
    var guard = ArgumentCaptor.forClass(BooleanSupplier.class);
    verify(create).addCheck(guard.capture());
    when(this.guild.getRoles()).thenReturn(Collections.nCopies(230, this.award));
    assertThat(guard.getValue().getAsBoolean()).isFalse();
  }

  @Test
  void renames_by_id_and_deletes_only_when_authoritatively_retired() throws Exception {
    this.publishRole();
    this.state.created("10", "30", KEY);
    var edit = mock(RoleManager.class, RETURNS_SELF);
    when(this.award.getManager()).thenReturn(edit);
    when(edit.submit()).thenReturn(CompletableFuture.completedFuture(null));
    this.sync(parse(ITEM.replace(NAME, "🥇 Чемпион Sumo Duel")));
    verify(edit).setName("🥇 Чемпион Sumo Duel");
    verify(edit).submit();
    this.sync(DiscordTopRoles.UNAVAILABLE);
    verify(this.award, never()).delete();
    assertThat(DiscordRoleCatalog.reconcile(this.guild, DiscordTopRoles.EMPTY, this.state, this.file, () -> false)).isEqualTo(Progress.BLOCKED);
    verify(this.award, never()).delete();
    var deletion = completed();
    when(this.award.delete()).thenReturn(deletion);
    this.sync(DiscordTopRoles.EMPTY);
    this.sync(DiscordTopRoles.EMPTY);
    verify(deletion).submit();
    assertThat(this.state.topRoles("10")).isEmpty();
  }

  @Test
  void elevated_permissions_block_grant_and_deletion_even_after_planning() throws Exception {
    this.publishRole();
    this.state.created("10", "30", KEY);
    var grants = parse(ITEM).grants(this.state.topRoles("10"));
    var change = DiscordAssignments.prepare(this.guild, this.state.members("10"), SNAPSHOT, grants).get(0);
    when(this.award.getPermissionsRaw()).thenReturn(Permission.VIEW_CHANNEL.getRawValue());
    assertThat(change.apply(() -> true)).isFalse();
    verify(this.guild, never()).addRoleToMember(this.user, this.award);
    assertThat(this.sync(DiscordTopRoles.EMPTY)).isEqualTo(Progress.BLOCKED);
    verify(this.award, never()).delete();
    assertThat(this.state.topRoles("10")).containsEntry("30", KEY);
  }

  @Test
  void unavailable_rankings_preserve_grants_but_unlinking_still_revokes_them() throws Exception {
    this.publishRole();
    this.state.created("10", "30", KEY);
    var members = this.state.members("10");
    members.put("50", new Managed(Set.of("30"), null));
    when(this.user.getRoles()).thenReturn(List.of(this.award));
    var paused = DiscordTopRoles.UNAVAILABLE.grants(this.state.topRoles("10"));
    assertThat(DiscordAssignments.prepare(this.guild, members, SNAPSHOT, paused)).isEmpty();
    var unlinked = new DiscordSnapshot("10", 5, Set.of(), Set.of(), Map.of());
    assertThat(DiscordAssignments.prepare(this.guild, members, unlinked, paused).get(0).remove()).containsExactly("30");
    when(this.guild.isLoaded()).thenReturn(false);
    assertThat(this.sync(DiscordTopRoles.EMPTY)).isEqualTo(Progress.BLOCKED);
    verify(this.award, never()).delete();
  }

  @Test
  void resumes_large_catalogs_without_duplicate_grants_or_unbounded_work() throws Exception {
    var names = IntStream.rangeClosed(1, 11)
        .mapToObj(index -> ITEM.replace(KEY, KEY + index).replace(NAME, NAME + index)).collect(Collectors.joining(","));
    var catalog = parse(names);
    var counter = new AtomicInteger();
    var create = this.creation();
    when(create.submit()).thenAnswer(call -> {
      var role = mock(Role.class);
      int index = counter.incrementAndGet();
      String id = Integer.toString(index + 100);
      when(role.getId()).thenReturn(id);
      when(role.getName()).thenReturn(NAME + index);
      when(this.guild.getRoleById(id)).thenReturn(role);
      return CompletableFuture.completedFuture(role);
    });
    assertThat(this.sync(catalog)).isEqualTo(Progress.MORE);
    var restored = DiscordState.load(this.file);
    assertThat(restored.topRoles("10")).hasSize(10);
    assertThat(DiscordRoleCatalog.reconcile(this.guild, catalog, restored, this.file, () -> true)).isEqualTo(Progress.DONE);
    verify(this.guild, times(11)).createRole();
    assertThat(DiscordState.load(this.file).topRoles("10")).hasSize(11);
  }

  @Test
  void missing_acknowledgement_does_not_establish_ownership_of_a_matching_role() throws Exception {
    var create = this.creation();
    when(create.submit()).thenReturn(CompletableFuture.failedFuture(new IOException("No acknowledgement")));
    var desired = parse(ITEM);
    assertThatThrownBy(() -> this.sync(desired)).isInstanceOf(IllegalStateException.class);
    this.publishRole();
    assertThat(this.sync(desired)).isEqualTo(Progress.BLOCKED);
    verify(this.guild).createRole();
    assertThat(this.state.topRoles("10")).isEmpty();
    this.sync(DiscordTopRoles.EMPTY);
    verify(this.award, never()).delete();
  }

  @Test
  void refuses_to_distribute_roles_with_channel_specific_access() {
    this.publishRole();
    this.state.created("10", "30", KEY);
    var channel = mock(GuildChannel.class);
    var container = mock(IPermissionContainer.class);
    var override = mock(PermissionOverride.class);
    when(this.guild.getChannels(true)).thenReturn(List.of(channel));
    when(channel.getPermissionContainer()).thenReturn(container);
    when(container.getPermissionOverride(this.award)).thenReturn(override);
    when(override.getAllowedRaw()).thenReturn(Permission.VIEW_CHANNEL.getRawValue());
    var grants = parse(ITEM).grants(this.state.topRoles("10"));
    assertThat(DiscordAssignments.prepare(this.guild, this.state.members("10"), SNAPSHOT, grants)).isEmpty();
    assertThat(this.state.members("10")).isEmpty();
  }

  private Progress sync(DiscordTopRoles desired) throws IOException {
    return DiscordRoleCatalog.reconcile(this.guild, desired, this.state, this.file, () -> true);
  }

  private void publishRole() {
    when(this.guild.getRoles()).thenReturn(List.of(this.award));
    when(this.guild.getRoleById("30")).thenReturn(this.award);
    when(this.guild.getRolesByName(NAME, true)).thenReturn(List.of(this.award));
  }

  private RoleAction creation() {
    var create = mock(RoleAction.class, RETURNS_SELF);
    when(this.guild.createRole()).thenReturn(create);
    when(create.submit()).thenReturn(CompletableFuture.completedFuture(this.award));
    return create;
  }

  private static DiscordTopRoles parse(String items) {
    var json = JsonParser.parseString("{\"topRoles\":[" + items + "]}").getAsJsonObject();
    return DiscordTopRoles.parse(json, Set.of("50"));
  }

  @SuppressWarnings("unchecked")
  private static AuditableRestAction<Void> completed() {
    var action = (AuditableRestAction<Void>) mock(AuditableRestAction.class, RETURNS_SELF);
    when(action.submit()).thenReturn(CompletableFuture.completedFuture(null));
    return action;
  }
}
