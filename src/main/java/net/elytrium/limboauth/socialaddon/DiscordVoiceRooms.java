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
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.VoiceChannel;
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
  private volatile Set<String> tracked = Set.of();
  private final Map<String, Long> moving = new HashMap<>();
  private final Map<String, Edit> edits = new HashMap<>();
  private DiscordRoomState state;
  private long nextSweep;

  record Settings(String guildId, String channelId, int userLimit) {

    private static final Settings DISABLED = new Settings("", "", 0);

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
      return new Settings(guildId, DiscordSnapshot.id(rooms.get("channelId")), limit.getAsInt());
    }
  }

  // A successful HTTP response can arrive before the corresponding gateway event.
  private record Edit(Predicate<VoiceChannel> applied, long deadline) { }

  record Option(String id, String name, String category, boolean available) { }

  DiscordVoiceRooms(Supplier<JDA> connection, Path file) {
    this.connection = connection;
    this.file = file;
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
    var managed = this.tracked;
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
    if (joined != null && this.tracked.contains(joined.getId())) {
      this.submit(() -> this.observed(joined.getId(), event.getMember()));
    }
    if (left != null && this.tracked.contains(left.getId())) {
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
      this.submit(this::reconcile);
    }
  }

  private void reconcile() {
    var current = this.settings;
    var client = this.connection.get();
    if (client == null) {
      return;
    }
    for (String id : this.tracked) {
      var guild = client.getGuildById(this.state.get(id).guildId());
      if (guild == null) {
        continue;
      }
      var room = guild.getVoiceChannelById(id);
      if (room == null || room.getMembers().isEmpty()) {
        this.run(() -> this.cleanup(id), null);
      } else {
        this.moving.remove(id);
      }
    }
    if (!current.channelId().isEmpty() && !this.tracked.contains(current.channelId())) {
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
    if (member.getUser().isBot() || member.isPending() || !this.waiting(guild, member, expected) || this.tracked.contains(expected.channelId())) {
      return;
    }
    var source = guild.getVoiceChannelById(expected.channelId());
    if (source == null || !available(source)) {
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
        move.addCheck(() -> this.waiting(guild, member, expected));
        await(move);
        this.moving.put(destination.getId(), System.nanoTime() + GATEWAY_DELAY);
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
        action.addMemberPermissionOverride(override.getIdLong(), override.getAllowedRaw(), override.getDeniedRaw());
      } else {
        action.addRolePermissionOverride(override.getIdLong(), override.getAllowedRaw(), override.getDeniedRaw());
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
    this.tracked = this.state.ids();
  }

  void handle(Request request) {
    if (!this.submit(() -> request.reply().accept(this.execute(request)), request)) {
      request.reply().accept("Бот занят. Повторите команду чуть позже.");
    }
  }

  private boolean ownerPresent(Request request) {
    var guild = request.guild();
    return this.current(guild) && this.enabled(guild.getId()) && !request.channelId().equals(this.settings.channelId())
        && guild.getMemberById(request.actor().getId()) == request.actor() && present(request.actor(), request.channelId());
  }

  private String execute(Request request) throws IOException {
    var saved = this.state.get(request.channelId());
    var channel = request.guild().getVoiceChannelById(request.channelId());
    if (saved == null || channel == null || !saved.guildId().equals(request.guild().getId())
        || !saved.ownerId().equals(request.actor().getId()) || !this.ownerPresent(request)) {
      return "Управлять комнатой может только её владелец, пока он находится в ней.";
    }
    var pending = this.edits.remove(channel.getId());
    if (pending != null && System.nanoTime() - pending.deadline() < 0 && !pending.applied().test(channel)) {
      this.edits.put(channel.getId(), pending);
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
        return this.kick(request);
      case "lock":
      case "unlock":
        return this.access(request, channel, saved);
      default:
        return "Неизвестная команда комнаты.";
    }
  }

  private void expect(VoiceChannel channel, Predicate<VoiceChannel> applied) {
    this.edits.put(channel.getId(), new Edit(applied, System.nanoTime() + GATEWAY_DELAY));
  }

  private String kick(Request request) {
    var guild = request.guild();
    var target = guild.getMemberById(request.targetId());
    if (target == null || target.getId().equals(request.actor().getId()) || !present(target, request.channelId())
        || target.hasPermission(Permission.ADMINISTRATOR) || target.getUser().isBot()) {
      return "Выберите другого участника своей комнаты.";
    }
    var kick = guild.kickVoiceMember(target);
    kick.addCheck(() -> this.ownerPresent(request) && guild.getMemberById(request.targetId()) == target
        && present(target, request.channelId()) && !target.hasPermission(Permission.ADMINISTRATOR));
    await(kick);
    return "Участник отключён от комнаты.";
  }

  private String access(Request request, VoiceChannel channel, Room saved) throws IOException {
    boolean lock = "lock".equals(request.action());
    if (!lock && saved.beforeLock().isEmpty()) {
      return "Комната уже открыта.";
    }
    long owner = request.actor().getIdLong();
    var original = saved.beforeLock();
    if (lock && !original.isEmpty()) {
      return DiscordRoomAccess.matches(channel, owner, original, true)
          ? "Комната уже закрыта." : "Права изменились. Сначала выполните /room unlock.";
    }
    if (original.isEmpty()) {
      original = DiscordRoomAccess.capture(channel, owner);
      this.save(channel.getId(), new Room(saved.guildId(), saved.ownerId(), original));
    }
    var update = DiscordRoomAccess.change(channel, owner, original, lock);
    update.addCheck(() -> this.ownerPresent(request));
    await(update);
    var snapshot = original;
    this.expect(channel, updated -> DiscordRoomAccess.matches(updated, owner, snapshot, lock));
    if (!lock) {
      this.save(channel.getId(), new Room(saved.guildId(), saved.ownerId(), Map.of()));
    }
    return lock ? "Вход в комнату закрыт." : "Вход в комнату открыт.";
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
        this.tracked = this.state.ids();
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
    this.worker.shutdownNow();
  }
}
