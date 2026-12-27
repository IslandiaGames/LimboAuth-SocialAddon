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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.luckperms.api.LuckPerms;
import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.context.ImmutableContextSet;
import net.luckperms.api.messaging.MessagingService;
import net.luckperms.api.model.data.DataMutateResult;
import net.luckperms.api.model.data.NodeMap;
import net.luckperms.api.model.group.Group;
import net.luckperms.api.model.group.GroupManager;
import net.luckperms.api.model.user.User;
import net.luckperms.api.model.user.UserManager;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.NodeBuilderRegistry;
import net.luckperms.api.node.matcher.NodeMatcher;
import net.luckperms.api.node.matcher.NodeMatcherFactory;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.node.types.PermissionNode;
import org.junit.jupiter.api.Test;

class StaffGroupSyncTest {

  @Test
  void rejects_the_entire_malformed_snapshot_before_accessing_luckperms() {
    var malformed = List.of("null", "{}", "\"default\"", "[null]", "[1]", "[true]", "[{}]", "[\"\"]", "[\"bad group\"]",
        "[\"bad\\nname\"]", "[\"islandia-staff-default\"]", "[\"ISLANDIA-STAFF-OPERATOR\"]",
        "[\"islandia-store-premium\"]", "[\"0123456789012345678901234567890123456\"]");
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      for (String invalidGroups : malformed) {
        var snapshot = new JsonObject();
        snapshot.add("00000000-0000-0000-0000-000000000001", JsonParser.parseString("[\"default\"]"));
        snapshot.add("00000000-0000-0000-0000-000000000002", JsonParser.parseString(invalidGroups));
        assertThatThrownBy(() -> new StaffGroupSync().apply(snapshot)).as("groups=%s", invalidGroups).isInstanceOf(IllegalArgumentException.class);
      }
      provider.verifyNoInteractions();
    }
  }

  @Test
  void rejects_invalid_player_ids_before_accessing_luckperms() {
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      for (String invalidId : List.of("invalid", "0-0-0-0-0", "00000000-0000-0000-0000-00000000000z")) {
        var snapshot = new JsonObject();
        snapshot.add(invalidId, JsonParser.parseString("[]"));
        assertThatThrownBy(() -> new StaffGroupSync().apply(snapshot)).as("id=%s", invalidId).isInstanceOf(IllegalArgumentException.class);
      }
      provider.verifyNoInteractions();
    }
  }

  @Test
  void rejects_missing_snapshots_and_duplicate_uuid_aliases_without_touching_grants() {
    var snapshot = new JsonObject();
    snapshot.add("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", JsonParser.parseString("[\"default\"]"));
    snapshot.add("AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA", JsonParser.parseString("[]"));
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      var sync = new StaffGroupSync();
      assertThatThrownBy(() -> sync.apply(null)).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> sync.apply(snapshot)).isInstanceOf(IllegalArgumentException.class);
      provider.verifyNoInteractions();
    }
  }

  @Test
  void an_authoritative_empty_snapshot_removes_only_owned_global_staff_grants() {
    var staff = parent("islandia-staff-mvp");
    var paid = parent("islandia-store-premium");
    var independent = parent("admin");
    var unmanaged = parent("islandia-staff-custom");
    var temporary = parent("islandia-staff-mvp");
    when(temporary.hasExpiry()).thenReturn(true);
    var scoped = parent("islandia-staff-mvp");
    when(scoped.getContexts().isEmpty()).thenReturn(false);
    var negative = parent("islandia-staff-mvp");
    when(negative.getValue()).thenReturn(false);
    var player = new StoredPlayer(List.of(staff, paid, independent, unmanaged, temporary, scoped, negative));
    player.group("islandia-staff-mvp", true);
    player.group("islandia-staff-custom", false);
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      provider.when(LuckPermsProvider::get).thenReturn(player.api);
      var sync = new StaffGroupSync();
      sync.apply(new JsonObject());
      sync.apply(new JsonObject());
      assertThat(player.stored).containsExactlyInAnyOrder(paid, independent, unmanaged, temporary, scoped, negative);
      verify(player.users).saveUser(player.user);
      verify(player.messenger).pushUserUpdate(player.user);
    }
  }

  @Test
  void default_is_an_explicit_staff_assignment_and_preserves_a_suppressed_purchase() {
    var paid = parent("islandia-store-premium");
    when(paid.getValue()).thenReturn(false);
    var player = new StoredPlayer(List.of(paid));
    player.group("default", false);
    player.group("islandia-staff-default", true);
    var snapshot = new JsonObject();
    snapshot.add(player.id.toString(), JsonParser.parseString("[\"default\"]"));
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      provider.when(LuckPermsProvider::get).thenReturn(player.api);
      new StaffGroupSync().apply(snapshot);
      assertThat(player.stored).contains(paid).hasSize(2);
      assertThat(player.stored.stream().filter(node -> node instanceof InheritanceNode)
          .map(node -> ((InheritanceNode) node).getGroupName())).containsExactlyInAnyOrder("islandia-store-premium", "islandia-staff-default");
      assertThat(paid.getValue()).isFalse();
      verify(player.users).saveUser(player.user);
    }
  }

  @Test
  void retries_a_failed_save_even_when_the_cached_user_already_has_the_desired_nodes() {
    var staff = parent("islandia-staff-mvp");
    var paid = parent("islandia-store-premium");
    var player = new StoredPlayer(List.of(staff, paid));
    player.group("islandia-staff-mvp", true);
    when(player.users.saveUser(player.user)).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("storage unavailable")))
        .thenAnswer(invocation -> player.save());
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      provider.when(LuckPermsProvider::get).thenReturn(player.api);
      var sync = new StaffGroupSync();
      assertThatThrownBy(() -> sync.apply(new JsonObject())).isInstanceOf(IllegalStateException.class);
      assertThat(player.cached).containsExactly(paid);
      assertThat(player.stored).containsExactlyInAnyOrder(staff, paid);
      verify(player.messenger, never()).pushUserUpdate(any(User.class));
      sync.apply(new JsonObject());
      sync.apply(new JsonObject());
      assertThat(player.stored).containsExactly(paid);
      verify(player.users, times(2)).saveUser(player.user);
      verify(player.messenger).pushUserUpdate(player.user);
    }
  }

  @Test
  void publishes_a_saved_assignment_or_removal_only_once_and_defers_group_reload_until_all_saves() {
    var api = mock(LuckPerms.class);
    var messenger = mock(MessagingService.class);
    when(api.getMessagingService()).thenReturn(Optional.of(messenger));
    var updates = new StaffGroupSync.Updates();
    updates.publish(api);
    verify(api, never()).getMessagingService();
    var user = mock(User.class);
    updates.userSaved(user);
    updates.publish(api);
    updates.publish(api);
    verify(messenger).pushUserUpdate(user);
    updates.userSaved(user);
    updates.groupSaved();
    updates.userSaved(user);
    verify(messenger, never()).pushUpdate();
    updates.publish(api);
    verify(messenger).pushUpdate();
    verify(messenger, times(1)).pushUserUpdate(user);
  }

  @Test
  void retries_flush_after_a_messaging_failure_even_if_no_more_data_has_changed() {
    var api = mock(LuckPerms.class);
    var messenger = mock(MessagingService.class);
    var user = mock(User.class);
    when(api.getMessagingService()).thenReturn(Optional.of(messenger));
    doThrow(new IllegalStateException("unavailable")).when(messenger).pushUserUpdate(user);
    var updates = new StaffGroupSync.Updates();
    updates.userSaved(user);
    assertThatThrownBy(() -> updates.publish(api)).isInstanceOf(IllegalStateException.class);
    when(api.getMessagingService()).thenReturn(Optional.empty());
    assertThatThrownBy(() -> updates.publish(api)).isInstanceOf(IllegalStateException.class);
    when(api.getMessagingService()).thenReturn(Optional.of(messenger));
    updates.publish(api);
    updates.publish(api);
    verify(messenger).pushUpdate();
    verify(messenger).pushUserUpdate(user);
  }

  @Test
  void stale_operator_requests_cannot_recreate_a_group_or_clear_an_existing_assignment() {
    var previous = parent("islandia-staff-admin");
    var player = new StoredPlayer(List.of(previous));
    player.group("islandia-staff-admin", true);
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      provider.when(LuckPermsProvider::get).thenReturn(player.api);
      var sync = new StaffGroupSync();
      for (String name : List.of("operator", "OPERATOR", "islandia.operator", "Islandia.Operator")) {
        var snapshot = new JsonObject();
        snapshot.add(player.id.toString(), JsonParser.parseString("[\"" + name + "\"]"));
        assertThat(sync.exists(name)).isFalse();
        assertThatThrownBy(() -> sync.apply(snapshot, Set.of(player.id))).isInstanceOf(IllegalStateException.class);
        assertThat(player.stored).containsExactly(previous);
      }
      verify(player.groups, never()).loadGroup(anyString());
      verify(player.users, never()).saveUser(player.user);
    }
  }

  @Test
  void an_outdated_staff_entry_does_not_block_other_recipients() {
    var player = new StoredPlayer(List.of());
    player.group("default", false);
    player.group("islandia-staff-default", true);
    var snapshot = new JsonObject();
    snapshot.add(player.id.toString(), JsonParser.parseString("[\"default\"]"));
    snapshot.add(UUID.randomUUID().toString(), JsonParser.parseString("[\"operator\"]"));
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      provider.when(LuckPermsProvider::get).thenReturn(player.api);
      assertThatThrownBy(() -> new StaffGroupSync().apply(snapshot)).isInstanceOf(IllegalStateException.class);
      verify(player.users).saveUser(player.user);
      verify(player.messenger).pushUserUpdate(player.user);
      verify(player.groups, never()).loadGroup("operator");
    }
  }

  @Test
  void missing_requested_group_preserves_the_previous_grant_and_does_not_acknowledge_delivery() {
    var previous = parent("islandia-staff-mvp");
    var player = new StoredPlayer(List.of(previous));
    player.group("islandia-staff-mvp", true);
    var snapshot = new JsonObject();
    snapshot.add(player.id.toString(), JsonParser.parseString("[\"missing\"]"));
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      provider.when(LuckPermsProvider::get).thenReturn(player.api);
      assertThatThrownBy(() -> new StaffGroupSync().apply(snapshot, Set.of(player.id))).isInstanceOf(IllegalStateException.class);
      assertThat(player.stored).containsExactly(previous);
      verify(player.users, never()).saveUser(player.user);
    }
  }

  @Test
  void explicit_delivery_ignores_unrelated_invalid_destinations_and_keeps_other_players_untouched() {
    var player = new StoredPlayer(List.of());
    player.group("default", false);
    player.group("islandia-staff-default", true);
    var snapshot = new JsonObject();
    snapshot.add(player.id.toString(), JsonParser.parseString("[\"default\"]"));
    snapshot.add(UUID.randomUUID().toString(), JsonParser.parseString("[\"missing\"]"));
    try (var provider = mockStatic(LuckPermsProvider.class)) {
      provider.when(LuckPermsProvider::get).thenReturn(player.api);
      new StaffGroupSync().apply(snapshot, Set.of(player.id));
      assertThat(player.stored).hasSize(1);
      verify(player.users).loadUser(player.id);
      verify(player.users).saveUser(player.user);
    }
  }

  @Test
  void an_unchanged_owned_grant_or_cleared_tombstone_needs_no_user_load() {
    var media = parent("islandia-staff-media");
    var unmanaged = parent("islandia-staff-custom");
    var expired = parent("islandia-staff-legacy");
    when(expired.hasExpiry()).thenReturn(true);
    assertThat(StaffGroupSync.alreadyApplied(List.of(), Set.of(), name -> false)).isTrue();
    assertThat(StaffGroupSync.alreadyApplied(List.of(media, unmanaged, expired), Set.of("islandia-staff-media"), "islandia-staff-media"::equals)).isTrue();
    assertThat(StaffGroupSync.alreadyApplied(List.of(media), Set.of(), name -> true)).isFalse();
  }

  @Test
  void old_wrapper_names_stay_stable_and_long_real_groups_fit_luckperms_storage() {
    assertThat(StaffGroupSync.wrapperName("media")).isEqualTo("islandia-staff-media");
    String limit = "abcdefghijklmnopqrstu";
    assertThat(StaffGroupSync.wrapperName(limit)).isEqualTo("islandia-staff-" + limit);
    String name = limit + "v";
    assertThat(StaffGroupSync.wrapperName(name)).startsWith("islandia-staff-~").hasSize(36)
        .isEqualTo(StaffGroupSync.wrapperName(name)).isNotEqualTo(StaffGroupSync.wrapperName(name + "w"));
    assertThat(StaffGroupSync.wrapperName("media.community")).startsWith("islandia-staff-~");
  }

  @Test
  void only_removes_the_last_staff_grant_and_preserves_paid_independent_and_scoped_nodes() {
    var data = mock(NodeMap.class);
    var user = mock(User.class);
    var staff = parent("islandia-staff-admin");
    var independent = parent("admin");
    var paid = parent("premium");
    var reserved = parent("islandia-staff-custom");
    var temporary = parent("islandia-staff-admin");
    when(temporary.hasExpiry()).thenReturn(true);
    when(user.getNodes()).thenReturn(List.of(staff, independent, paid, reserved, temporary));
    when(user.data()).thenReturn(data);
    when(data.remove(staff)).thenReturn(DataMutateResult.SUCCESS);
    var sync = new StaffGroupSync();
    assertThat(sync.updateUser(user, new HashSet<>(Set.of("islandia-staff-admin")), "islandia-staff-admin"::equals)).isFalse();
    verify(data, never()).remove(staff);
    assertThat(sync.updateUser(user, new HashSet<>(), "islandia-staff-admin"::equals)).isTrue();
    verify(data).remove(staff);
    for (var node : List.of(independent, paid, temporary, reserved)) {
      verify(data, never()).remove(node);
    }
  }

  private static InheritanceNode parent(String name) {
    var node = mock(InheritanceNode.class);
    var contexts = mock(ImmutableContextSet.class);
    when(contexts.isEmpty()).thenReturn(true);
    when(node.getContexts()).thenReturn(contexts);
    when(node.getValue()).thenReturn(true);
    when(node.getGroupName()).thenReturn(name);
    when(node.getKey()).thenReturn("group." + name);
    return node;
  }

  private static final class StoredPlayer {

    private final UUID id = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private final LuckPerms api = mock(LuckPerms.class);
    private final UserManager users = mock(UserManager.class);
    private final GroupManager groups = mock(GroupManager.class);
    private final User user = mock(User.class);
    private final MessagingService messenger = mock(MessagingService.class);
    private final PermissionNode marker = mock(PermissionNode.class);
    private final Map<String, Group> available = new HashMap<>();
    private final Set<Node> cached = new LinkedHashSet<>();
    private final Set<Node> stored = new LinkedHashSet<>();

    private StoredPlayer(Collection<Node> initial) {
      this.cached.addAll(initial);
      this.stored.addAll(initial);
      when(this.api.getUserManager()).thenReturn(this.users);
      when(this.api.getGroupManager()).thenReturn(this.groups);
      when(this.api.getMessagingService()).thenReturn(Optional.of(this.messenger));
      when(this.user.getNodes()).thenAnswer(invocation -> List.copyOf(this.cached));
      var data = mock(NodeMap.class);
      when(this.user.data()).thenReturn(data);
      when(data.add(any(Node.class))).thenAnswer(invocation -> this.cached.add(invocation.getArgument(0))
          ? DataMutateResult.SUCCESS : DataMutateResult.FAIL_ALREADY_HAS);
      when(data.remove(any(Node.class))).thenAnswer(invocation -> this.cached.remove(invocation.getArgument(0))
          ? DataMutateResult.SUCCESS : DataMutateResult.FAIL_LACKS);
      when(this.users.loadUser(this.id)).thenReturn(CompletableFuture.completedFuture(this.user));
      when(this.users.saveUser(this.user)).thenAnswer(invocation -> this.save());
      when(this.groups.loadGroup(anyString())).thenAnswer(invocation -> CompletableFuture.completedFuture(
          Optional.ofNullable(this.available.get(invocation.getArgument(0)))));
      var matchers = mock(NodeMatcherFactory.class);
      when(this.api.getNodeMatcherFactory()).thenReturn(matchers);
      NodeMatcher<Node> staff = node -> node.getKey().startsWith("group.islandia-staff-");
      when(matchers.keyStartsWith("group.islandia-staff-")).thenReturn(staff);
      when(this.users.searchAll(staff)).thenAnswer(invocation -> {
        Collection<Node> matches = this.stored.stream().filter(staff).toList();
        Map<UUID, Collection<Node>> result = matches.isEmpty() ? Map.of() : Map.of(this.id, matches);
        return CompletableFuture.completedFuture(result);
      });
      this.builders();
    }

    private void builders() {
      var builders = mock(NodeBuilderRegistry.class);
      when(this.api.getNodeBuilderRegistry()).thenReturn(builders);
      var permission = mock(PermissionNode.Builder.class);
      when(builders.forPermission()).thenReturn(permission);
      when(permission.permission("islandia.staff.managed-group")).thenReturn(permission);
      when(permission.build()).thenReturn(this.marker);
      when(builders.forInheritance()).thenAnswer(invocation -> {
        var inheritance = mock(InheritanceNode.Builder.class);
        when(inheritance.group(anyString())).thenAnswer(group -> {
          var node = parent(group.getArgument(0));
          when(inheritance.build()).thenReturn(node);
          return inheritance;
        });
        return inheritance;
      });
    }

    private void group(String name, boolean managed) {
      var group = mock(Group.class);
      var data = mock(NodeMap.class);
      when(group.data()).thenReturn(data);
      when(data.add(any(Node.class))).thenReturn(DataMutateResult.FAIL_ALREADY_HAS);
      when(group.getNodes()).thenReturn(managed ? List.of(this.marker) : List.of());
      this.available.put(name, group);
    }

    private CompletableFuture<Void> save() {
      this.stored.clear();
      this.stored.addAll(this.cached);
      return CompletableFuture.completedFuture(null);
    }
  }
}
