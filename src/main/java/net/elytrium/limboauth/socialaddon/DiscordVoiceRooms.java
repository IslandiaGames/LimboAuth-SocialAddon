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

import static net.elytrium.limboauth.socialaddon.DiscordAssignments.await;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel;
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.elytrium.limboauth.socialaddon.DiscordRoomCommands.Request;
import net.elytrium.limboauth.socialaddon.DiscordRoomState.Room;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class DiscordVoiceRooms extends ListenerAdapter implements AutoCloseable {

  private static final Logger LOGGER = LoggerFactory.getLogger(DiscordVoiceRooms.class);
  private static final long SWEEP_INTERVAL = TimeUnit.SECONDS.toNanos(30);
  private static final long GATEWAY_DELAY = TimeUnit.SECONDS.toNanos(10);
  private static final String RETRY = "Не удалось изменить комнату. Проверьте права бота или повторите позже.";
  private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(128), task -> {
    Thread thread = new Thread(task, "discord-voice-rooms");
    thread.setDaemon(true);
    return thread;
  });
  private final DiscordRoomCommands commands = new DiscordRoomCommands(this::handle);
  private final Supplier<JDA> connection;
  private final Path file;
  private volatile Settings settings = Settings.DISABLED;
  private final DiscordRoomPanel panel;
  private final DiscordRoomControls controls;
  private volatile Map<String, String> owners = Map.of();
  private final Map<String, Long> moving = new HashMap<>();
  private final Map<String, Edit> edits = new HashMap<>();
  private DiscordRoomState state;
  private long nextSweep;

  record Settings(String guildId, String channelId, int userLimit, String panelChannelId) {

    private static final Settings DISABLED = new Settings("", "", 0, "");

    static Settings parse(String guildId, JsonObject snapshot) {
      if (!snapshot.has("voiceRooms")) {
        return DISABLED;
      }
      var rooms = snapshot.getAsJsonObject("voiceRooms");
      var enabled = rooms.getAsJsonPrimitive("enabled");
      if (enabled == null || !enabled.isBoolean()) {
        throw new IllegalArgumentException("Invalid voice room switch");
      }
      if (!enabled.getAsBoolean()) {
        return DISABLED;
      }
      var limit = rooms.getAsJsonPrimitive("userLimit");
      if (limit == null || !limit.isNumber() || !limit.getAsString().matches("[0-9]{1,2}")) {
        throw new IllegalArgumentException("Invalid voice room limit");
      }
      String source = DiscordSnapshot.id(rooms.get("channelId"));
      var value = rooms.get("panelChannelId");
      String panel = value == null || DiscordSnapshot.string(value).isEmpty() ? "" : DiscordSnapshot.id(value);
      if (source.equals(panel)) {
        throw new IllegalArgumentException("Invalid Discord panel channel");
      }
      return new Settings(guildId, source, limit.getAsInt(), panel);
    }
  }

  // A successful HTTP response can arrive before the corresponding gateway event.
  private record Edit(Predicate<VoiceChannel> applied, long deadline) { }

  record Option(String id, String name, String category, boolean available) { }

  DiscordVoiceRooms(Supplier<JDA> connection, Path file) {
    this.connection = connection;
    this.file = file;
    this.panel = new DiscordRoomPanel(connection, file.resolveSibling("discord-room-panel.json"));
    this.controls = new DiscordRoomControls(this::handle, this::owns, this.panel::matches);
  }

  DiscordRoomControls controls() {
    return this.controls;
  }

  List<Option> panelChannels(String guildId) {
    return this.panel.channels(guildId);
  }

  DiscordRoomCommands commands() {
    return this.commands;
  }

  boolean enabled(String guildId) {
    return this.settings.guildId().equals(guildId);
  }

  void select(String guildId, JsonObject snapshot) {
    Settings updated;
    try {
      updated = Settings.parse(guildId, snapshot);
      this.panel.select(updated.guildId(), updated.panelChannelId(), updated.channelId());
    } catch (RuntimeException error) {
      LOGGER.warn("Invalid Discord voice room settings, creation disabled");
      updated = Settings.DISABLED;
    }
    if (!this.settings.equals(updated)) {
      this.settings = updated;
      this.submit(this::reconcile);
    }
  }

  List<Option> channels(String guildId) {
    var client = this.connection.get();
    if (client == null || !client.getGatewayIntents().contains(GatewayIntent.GUILD_VOICE_STATES)) {
      throw new IllegalStateException("Discord voice states unavailable");
    }
    var guild = client.getGuildById(guildId);
    if (guild == null) {
      throw new IllegalArgumentException("Unknown Discord guild");
    }
    var managed = this.owners.keySet();
    return guild.getVoiceChannels().stream().filter(channel -> !managed.contains(channel.getId())).map(channel -> {
      var category = channel.getParentCategory();
      return new Option(channel.getId(), channel.getName(), category == null ? "" : category.getName(), available(channel));
    }).toList();
  }

  private static boolean available(VoiceChannel source) {
    var guild = source.getGuild();
    var bot = guild.getSelfMember();
    var parent = source.getParentCategory();
    return !source.equals(guild.getAfkChannel())
        && bot.hasPermission(source, Permission.VIEW_CHANNEL, Permission.VOICE_CONNECT, Permission.VOICE_MOVE_OTHERS,
            Permission.MANAGE_CHANNEL, Permission.MANAGE_PERMISSIONS)
        && (parent == null ? bot.hasPermission(Permission.MANAGE_CHANNEL) : bot.hasPermission(parent, Permission.MANAGE_CHANNEL))
        && canCopyOverrides(source, bot);
  }

  private static boolean canCopyOverrides(VoiceChannel source, Member bot) {
    var parent = source.getParentCategory();
    if (bot.hasPermission(Permission.ADMINISTRATOR) || parent != null && bot.hasPermission(parent, Permission.MANAGE_ROLES)) {
      return true;
    }
    long available = Permission.getRaw(bot.getPermissions()) & ~Permission.MANAGE_PERMISSIONS.getRawValue();
    return source.getPermissionOverrides().stream()
        .allMatch(entry -> Permission.getPermissions((entry.getAllowedRaw() | entry.getDeniedRaw()) & ~available).isEmpty());
  }

  @Override
  public void onGuildVoiceUpdate(@NotNull GuildVoiceUpdateEvent event) {
    var left = event.getChannelLeft();
    var joined = event.getChannelJoined();
    var current = this.settings;
    if (joined != null && this.owners.containsKey(joined.getId())) {
      this.submit(() -> this.observed(joined.getId(), event.getMember()));
    }
    if (left != null && this.owners.containsKey(left.getId())) {
      this.submit(() -> {
        this.observed(left.getId(), event.getMember());
        this.cleanup(left.getId());
      });
    }
    if (joined != null && current.guildId().equals(event.getGuild().getId()) && current.channelId().equals(joined.getId())) {
      this.submit(() -> this.enter(event.getGuild(), event.getMember(), current));
    }
  }

  private void observed(String channelId, Member member) {
    var room = this.state.get(channelId);
    if (room != null && room.ownerId().equals(member.getId())) {
      this.moving.remove(channelId);
    }
  }

  // Also covers missed gateway events, a reconnect or an interrupted deletion.
  void maintain() {
    long now = System.nanoTime();
    if (this.nextSweep == 0 || now - this.nextSweep >= 0) {
      this.nextSweep = now + SWEEP_INTERVAL;
      this.panel.maintain();
      this.submit(this::reconcile);
    }
  }

  private void reconcile() {
    var current = this.settings;
    var client = this.connection.get();
    if (client == null) {
      return;
    }
    for (String id : this.owners.keySet()) {
      this.run(() -> this.cleanup(id), null);
    }
    if (!current.channelId().isEmpty() && !this.owners.containsKey(current.channelId())) {
      var guild = client.getGuildById(current.guildId());
      var source = guild == null ? null : guild.getVoiceChannelById(current.channelId());
      if (source != null) {
        for (var member : source.getMembers()) {
          this.submit(() -> this.enter(guild, member, current));
        }
      }
    }
  }

  private boolean current(Guild guild) {
    var client = this.connection.get();
    return !this.worker.isShutdown() && client != null && client.getGuildById(guild.getId()) == guild;
  }

  private static boolean present(Member member, String id) {
    var voice = member.getVoiceState();
    var channel = voice == null ? null : voice.getChannel();
    return channel != null && id.equals(channel.getId());
  }

  private boolean waiting(Guild guild, Member member, Settings expected) {
    return expected == this.settings && this.current(guild) && guild.getMemberById(member.getId()) == member
        && present(member, expected.channelId());
  }

  private void enter(Guild guild, Member member, Settings expected) throws IOException {
    if (member.getUser().isBot() || member.isPending() || !this.waiting(guild, member, expected) || this.owners.containsKey(expected.channelId())) {
      return;
    }
    var source = guild.getVoiceChannelById(expected.channelId());
    if (source == null || !available(source) || this.awaitingTransfer(guild, member.getId())) {
      return;
    }
    var owned = this.state.owned(guild.getId(), member.getId());
    VoiceChannel destination;
    if (owned.isEmpty()) {
      destination = this.create(source, member, expected);
    } else {
      var deadline = this.moving.get(owned);
      if (deadline != null && System.nanoTime() - deadline < 0) {
        return;
      }
      destination = guild.getVoiceChannelById(owned);
      if (destination == null || !member.hasPermission(destination, Permission.VIEW_CHANNEL, Permission.VOICE_CONNECT)) {
        return;
      }
    }
    try {
      if (this.waiting(guild, member, expected)) {
        var move = guild.moveVoiceMember(member, destination);
        await(move.addCheck(() -> this.waiting(guild, member, expected)));
        this.moving.put(destination.getId(), System.nanoTime() + GATEWAY_DELAY);
        if (owned.isEmpty()) {
          this.notifyOwner(member, destination.getId());
        }
        return;
      }
    } catch (RuntimeException error) {
      this.submit(() -> this.cleanup(destination.getId()));
      throw error;
    }
    this.cleanup(destination.getId());
  }

  private VoiceChannel create(VoiceChannel source, Member member, Settings expected) throws IOException {
    var guild = source.getGuild();
    var action = guild.createVoiceChannel("🔊・Комната " + member.getEffectiveName(), source.getParentCategory()).setUserlimit(expected.userLimit());
    // Copy explicit restrictions too, including those for members who are not currently cached.
    for (var override : source.getPermissionOverrides()) {
      if (override.isMemberOverride()) {
        action = action.addMemberPermissionOverride(override.getIdLong(), override.getAllowedRaw(), override.getDeniedRaw());
      } else {
        action = action.addRolePermissionOverride(override.getIdLong(), override.getAllowedRaw(), override.getDeniedRaw());
      }
    }
    action.addCheck(() -> this.waiting(guild, member, expected));
    var room = await(action);
    try {
      this.save(room.getId(), new Room(guild.getId(), member.getId(), Map.of()));
    } catch (IOException | RuntimeException error) {
      var rollback = room.delete();
      rollback.addCheck(() -> this.current(guild) && room.getMembers().isEmpty());
      await(rollback);
      throw error;
    }
    return room;
  }

  private void cleanup(String id) throws IOException {
    var client = this.connection.get();
    var saved = this.state.get(id);
    if (client == null || saved == null || id.equals(this.settings.channelId())) {
      return;
    }
    Long deadline = this.moving.get(id);
    if (deadline != null && System.nanoTime() - deadline < 0) {
      return;
    }
    var guild = client.getGuildById(saved.guildId());
    if (guild == null || !this.current(guild)) {
      return;
    }
    var room = guild.getVoiceChannelById(id);
    if (room != null) {
      if (!room.getMembers().isEmpty()) {
        if (this.enabled(guild.getId()) && !this.pending(room)) {
          this.transferIfAbsent(room, this.recover(room, saved));
        }
        return;
      }
      var delete = room.delete();
      delete.addCheck(() -> this.current(guild) && !id.equals(this.settings.channelId())
          && guild.getVoiceChannelById(id) == room && room.getMembers().isEmpty());
      await(delete);
    }
    this.save(id, null);
    this.moving.remove(id);
    this.edits.remove(id);
  }

  private void save(String channelId, Room room) throws IOException {
    this.state.update(this.file, channelId, room);
    this.publishOwners();
  }

  private void publishOwners() {
    var snapshot = new HashMap<String, String>();
    for (String id : this.state.ids()) {
      snapshot.put(id, this.state.get(id).ownerId());
    }
    this.owners = Map.copyOf(snapshot);
  }

  private boolean owns(String id, String actor) {
    return !this.settings.channelId().isEmpty() && !id.equals(this.settings.channelId()) && actor.equals(this.owners.get(id));
  }

  void handle(Request request) {
    if (!this.submit(() -> request.reply().accept(this.execute(request)), request)) {
      request.reply().accept("Бот занят. Повторите команду чуть позже.");
    }
  }

  private boolean ownerPresent(Request request) {
    var guild = request.guild();
    return this.current(guild) && this.enabled(guild.getId()) && this.owns(request.channelId(), request.actor().getId())
        && request.valid().getAsBoolean()
        && guild.getMemberById(request.actor().getId()) == request.actor() && present(request.actor(), request.channelId());
  }

  private String execute(Request request) throws IOException {
    var saved = this.state.get(request.channelId());
    var channel = request.guild().getVoiceChannelById(request.channelId());
    if (saved == null || channel == null || !saved.guildId().equals(request.guild().getId()) || !this.current(request.guild())) {
      return "Управлять комнатой может только её владелец, пока он находится в ней.";
    }
    saved = this.recover(channel, saved);
    if (!this.ownerPresent(request)) {
      return "Управлять комнатой может только её владелец, пока он находится в ней.";
    }
    if (this.pending(channel)) {
      return "Discord ещё обновляет комнату. Повторите команду через несколько секунд.";
    }
    switch (request.action()) {
      case "name":
        String name = request.name();
        await(channel.getManager().setName(name).addCheck(() -> this.ownerPresent(request)));
        this.expect(channel, updated -> name.equals(updated.getName()));
        return "Название комнаты изменено.";
      case "limit":
        int limit = request.limit();
        await(channel.getManager().setUserLimit(limit).addCheck(() -> this.ownerPresent(request)));
        this.expect(channel, updated -> updated.getUserLimit() == limit);
        return request.limit() == 0 ? "Лимит снят." : "Лимит участников установлен на " + request.limit() + ".";
      case "kick":
        return this.kick(request, channel);
      case "entry":
      case "visibility":
      case "lock":
      case "unlock":
      case "hide":
      case "show":
      case "allow":
      case "deny":
      case "transfer":
        return this.access(request, channel, saved);
      default:
        return "Неизвестная команда комнаты.";
    }
  }

  private boolean pending(VoiceChannel channel) {
    var pending = this.edits.get(channel.getId());
    if (pending != null && System.nanoTime() - pending.deadline() < 0 && !pending.applied().test(channel)) {
      return true;
    }
    this.edits.remove(channel.getId());
    return false;
  }

  private void expect(VoiceChannel channel, Predicate<VoiceChannel> applied) {
    this.edits.put(channel.getId(), new Edit(applied, System.nanoTime() + GATEWAY_DELAY));
  }

  private String kick(Request request, VoiceChannel channel) {
    var guild = request.guild();
    var target = guild.getMemberById(request.targetId());
    if (target == null || target.getId().equals(request.actor().getId()) || !present(target, request.channelId())
        || protectedMember(channel, target)) {
      return "Выберите другого участника своей комнаты.";
    }
    var kick = guild.kickVoiceMember(target);
    await(kick.addCheck(() -> this.ownerPresent(request) && guild.getMemberById(request.targetId()) == target
        && present(target, request.channelId()) && !protectedMember(channel, target)));
    return "Участник отключён от комнаты.";
  }

  private static boolean protectedMember(VoiceChannel channel, Member target) {
    return target.getUser().isBot() || target.isOwner() || target.hasPermission(Permission.ADMINISTRATOR)
        || target.hasPermission(Permission.MANAGE_SERVER) || target.hasPermission(Permission.MANAGE_CHANNEL)
        || target.hasPermission(Permission.MANAGE_ROLES) || target.hasPermission(Permission.MODERATE_MEMBERS)
        || target.hasPermission(Permission.VOICE_MOVE_OTHERS) || target.hasPermission(Permission.VOICE_MUTE_OTHERS)
        || target.hasPermission(Permission.VOICE_DEAF_OTHERS) || target.hasPermission(channel, Permission.MANAGE_CHANNEL)
        || target.hasPermission(channel, Permission.MANAGE_PERMISSIONS) || target.hasPermission(channel, Permission.VOICE_MOVE_OTHERS)
        || target.hasPermission(channel, Permission.VOICE_MUTE_OTHERS) || target.hasPermission(channel, Permission.VOICE_DEAF_OTHERS);
  }

  private Room recover(VoiceChannel channel, Room saved) throws IOException {
    var recovered = DiscordRoomAccess.recover(channel, saved);
    if (recovered == saved && saved.pending() != null && !saved.ownerId().equals(saved.pending().next().ownerId()) && !this.pending(channel)) {
      // The gateway did not confirm the transfer. Discard its claim before letting the guest create another room.
      recovered = saved.withoutPending();
    }
    if (recovered != saved) {
      this.save(channel.getId(), recovered);
      this.ownerChanged(channel, saved, recovered);
    }
    return recovered;
  }

  // A transfer can succeed even if Discord loses the HTTP response. Check it before assigning another room.
  private boolean awaitingTransfer(Guild guild, String userId) throws IOException {
    for (String id : this.state.ids()) {
      var room = this.state.get(id);
      var pending = room.pending();
      if (pending == null || !guild.getId().equals(room.guildId()) || !userId.equals(pending.next().ownerId()) || userId.equals(room.ownerId())) {
        continue;
      }
      var channel = guild.getVoiceChannelById(id);
      if (channel != null && this.recover(channel, room).pending() != null) {
        return true;
      }
    }
    return false;
  }

  private boolean eligible(VoiceChannel room, Room saved, Member target) throws IOException {
    var rule = saved.members().get(target.getIdLong());
    return !target.getUser().isBot() && !target.isPending() && present(target, room.getId())
        && (rule == null || rule.granted()) && !this.awaitingTransfer(room.getGuild(), target.getId())
        && this.state.owned(saved.guildId(), target.getId()).isEmpty();
  }

  private void transferIfAbsent(VoiceChannel room, Room saved) throws IOException {
    var guild = room.getGuild();
    var owner = guild.getMemberById(saved.ownerId());
    if (owner != null && present(owner, room.getId())) {
      return;
    }
    for (var member : room.getMembers()) {
      if (this.eligible(room, saved, member)) {
        var plan = DiscordRoomAccess.plan(room, saved, "transfer", member.getIdLong());
        if (!plan.next().ownerId().equals(saved.ownerId())) {
          this.apply(room, saved, plan, () -> {
            var previous = guild.getMemberById(saved.ownerId());
            return this.current(guild) && this.enabled(guild.getId()) && !this.settings.channelId().equals(room.getId())
                && guild.getVoiceChannelById(room.getId()) == room && (previous == null || !present(previous, room.getId()))
                && present(member, room.getId());
          });
          return;
        }
      }
    }
  }

  private static boolean canJoin(Guild guild, Member member, String sourceId) {
    var source = guild.getVoiceChannelById(sourceId);
    return source != null && member.hasPermission(source, Permission.VIEW_CHANNEL, Permission.VOICE_CONNECT);
  }

  private String access(Request request, VoiceChannel channel, Room saved) throws IOException {
    String action = request.action();
    if (request.targetId().isEmpty()) {
      var plan = DiscordRoomAccess.plan(channel, saved, action, 0);
      return this.apply(channel, saved, plan, () -> this.ownerPresent(request)) ? plan.message() : RETRY;
    }
    var guild = request.guild();
    var cached = guild.getMemberById(request.targetId());
    boolean transfer = "transfer".equals(action);
    var target = cached == null && !transfer ? await(guild.retrieveMemberById(request.targetId())) : cached;
    if (target == null || target.getUser().isBot() || target.isPending() || target.getId().equals(request.actor().getId())) {
      return "Выберите другого участника сервера.";
    }
    boolean deny = "deny".equals(action);
    if (deny && protectedMember(channel, target)) {
      return "Нельзя ограничить доступ администрации.";
    }
    if (transfer && !this.eligible(channel, saved, target)) {
      return "Выберите участника этой комнаты, у которого ещё нет своей комнаты.";
    }
    if ("allow".equals(action) && !canJoin(guild, target, this.settings.channelId())) {
      return "Участнику недоступен канал создания комнат.";
    }
    var plan = DiscordRoomAccess.plan(channel, saved, action, target.getIdLong());
    boolean applied = this.apply(channel, saved, plan, () -> this.ownerPresent(request)
        && (!transfer || present(target, channel.getId())) && (!deny || !protectedMember(channel, target))
        && (!"allow".equals(action) || canJoin(guild, target, this.settings.channelId())));
    if (!applied) {
      return RETRY;
    }
    var rule = plan.next().members().get(target.getIdLong());
    if (deny && rule != null && !rule.granted() && present(target, channel.getId())
        && this.ownerPresent(request) && !protectedMember(channel, target)) {
      try {
        this.kick(request, channel);
      } catch (RuntimeException error) {
        return plan.message() + " Не удалось отключить участника.";
      }
    }
    return plan.message();
  }

  private boolean apply(VoiceChannel channel, Room saved, DiscordRoomAccess.Plan plan, BooleanSupplier valid) throws IOException {
    String id = channel.getId();
    if (!valid.getAsBoolean()) {
      return false;
    }
    if (!plan.prepared().equals(saved)) {
      this.save(id, plan.prepared());
    }
    var change = plan.change();
    if (change != null) {
      try {
        await(change.addCheck(valid));
      } catch (CancellationException cancelled) {
        this.save(id, saved);
        return false;
      } catch (RuntimeException error) {
        this.expect(channel, plan::matches);
        throw error;
      }
      this.expect(channel, plan::matches);
    }
    if (!plan.next().equals(plan.prepared())) {
      this.save(id, plan.next());
    }
    this.ownerChanged(channel, saved, plan.next());
    return true;
  }

  private void ownerChanged(VoiceChannel channel, Room previous, Room next) {
    if (!previous.ownerId().equals(next.ownerId())) {
      var owner = channel.getGuild().getMemberById(next.ownerId());
      if (owner != null) {
        this.notifyOwner(owner, channel.getId());
      }
    }
  }

  private void notifyOwner(Member owner, String id) {
    this.panel.notifyOwner(owner, id, () -> this.owns(id, owner.getId()));
  }

  private boolean submit(Task task) {
    return this.submit(task, null);
  }

  private boolean submit(Task task, Request request) {
    try {
      this.worker.execute(() -> this.run(task, request));
      return true;
    } catch (RejectedExecutionException rejected) {
      return false;
    }
  }

  private void run(Task task, Request request) {
    try {
      if (this.state == null) {
        this.state = DiscordRoomState.load(this.file);
        this.publishOwners();
      }
      task.run();
    } catch (IOException | RuntimeException error) {
      if (!this.worker.isShutdown()) {
        LOGGER.warn("Discord voice room operation failed reason={}", error.getClass().getSimpleName());
        if (request != null) {
          request.reply().accept(RETRY);
        }
      }
    }
  }

  @FunctionalInterface
  private interface Task {
    void run() throws IOException;
  }

  @Override
  public void close() {
    this.settings = Settings.DISABLED;
    this.panel.close();
    this.worker.shutdownNow();
  }
}
