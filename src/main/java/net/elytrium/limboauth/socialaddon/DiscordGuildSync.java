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

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.elytrium.limboauth.socialaddon.DiscordSnapshot.Link;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class DiscordGuildSync implements AutoCloseable {

  private static final Logger LOGGER = LoggerFactory.getLogger(DiscordGuildSync.class);
  private static final long INTERVAL = TimeUnit.MINUTES.toNanos(2);
  private static final long RETRY = TimeUnit.SECONDS.toNanos(30);
  private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(task -> {
    Thread thread = new Thread(task, "discord-guild-sync");
    thread.setDaemon(true);
    return thread;
  });
  private final Supplier<JDA> connection;
  private final Dao<SocialPlayer, String> socials;
  private final BiFunction<String, Object, JsonObject> post;
  private final Path file;
  private final DiscordProfiles profiles;
  private final DiscordVoiceRooms rooms;
  private final AtomicBoolean requested = new AtomicBoolean(true);
  private final AtomicLong generation = new AtomicLong();
  private volatile JDA attached;
  private long next;
  private String failure = "";

  DiscordGuildSync(Supplier<JDA> connection, Dao<SocialPlayer, String> socials, BiFunction<String, Object, JsonObject> post, Path file) {
    this.connection = connection;
    this.socials = socials;
    this.post = post;
    this.file = file;
    this.rooms = new DiscordVoiceRooms(connection, file.resolveSibling("discord-voice-rooms.json"));
    this.profiles = new DiscordProfiles(socials, post, () -> this.requested.set(true));
  }

  void start() {
    this.worker.scheduleWithFixedDelay(this::tick, 2, 3, TimeUnit.SECONDS);
  }

  void refresh() {
    this.generation.incrementAndGet();
    this.requested.set(true);
  }

  List<DiscordAssignments.Option> roles(String guildId) {
    var client = this.connection.get();
    if (client == null || !client.getGatewayIntents().contains(GatewayIntent.GUILD_MEMBERS)) {
      throw new IllegalStateException("Discord guild synchronization unavailable");
    }
    var guild = client.getGuildById(guildId);
    if (guild == null) {
      throw new IllegalArgumentException("Unknown Discord guild");
    }
    try {
      return DiscordAssignments.roles(guild, DiscordState.load(this.file).topRoles(guildId));
    } catch (IOException failure) {
      throw new IllegalStateException("Cannot verify Discord role ownership", failure);
    }
  }

  List<DiscordVoiceRooms.Option> panelChannels(String guildId) {
    return this.rooms.panelChannels(guildId);
  }

  List<DiscordVoiceRooms.Option> voiceChannels(String guildId) {
    return this.rooms.channels(guildId);
  }

  private Map<String, Link> links() throws SQLException {
    var builder = this.socials.queryBuilder().selectColumns(SocialPlayer.LOWERCASE_NICKNAME_FIELD, SocialPlayer.DISCORD_DB_FIELD);
    builder.where().isNotNull(SocialPlayer.DISCORD_DB_FIELD);
    Map<String, Link> links = new HashMap<>();
    for (var player : builder.query()) {
      String id = player.getDiscordID().toString();
      String name = player.getLowercaseNickname();
      if (!name.matches("[a-z0-9_]{1,16}") || links.put(id, new Link(id, name)) != null) {
        throw new IllegalStateException("Ambiguous Discord binding");
      }
    }
    return links;
  }

  void tick() {
    try {
      JDA client = this.connection.get();
      if (client == null || this.worker.isShutdown()) {
        return;
      }
      if (client != this.attached) {
        if (this.attached != null) {
          this.attached.removeEventListener(this.profiles, this.rooms, this.rooms.commands(), this.rooms.controls());
        }
        client.addEventListener(this.profiles, this.rooms, this.rooms.commands(), this.rooms.controls());
        this.attached = client;
        this.requested.set(true);
      }
      this.rooms.maintain();
      if (!this.requested.getAndSet(false) && System.nanoTime() - this.next < 0) {
        return;
      }
      this.next = System.nanoTime() + RETRY;
      this.synchronize(client, this.generation.get());
      this.next = System.nanoTime() + INTERVAL;
      if (!this.failure.isEmpty()) {
        LOGGER.info("Discord guild synchronization recovered");
        this.failure = "";
      }
    } catch (RuntimeException | IOException | SQLException error) {
      String reason = error instanceof IdentityRequestException request ? request.reason() : error.getClass().getSimpleName();
      if (!this.worker.isShutdown() && !this.failure.equals(reason)) {
        LOGGER.warn("Discord guild synchronization will retry reason={}", reason);
        this.failure = reason;
      }
    }
  }

  private void synchronize(JDA client, long revision) throws SQLException, IOException {
    var links = this.links();
    var response = this.post.apply("discord/sync", Map.of("links", links.values()));
    var snapshot = DiscordSnapshot.parse(response, links);
    var awards = DiscordTopRoles.parse(response, links.keySet());
    if (!this.current(client, revision)) {
      return;
    }
    var state = DiscordState.load(this.file);
    state.accept(snapshot);
    if (!Collections.disjoint(snapshot.roleIds(), state.topRoles(snapshot.guildId()).keySet())) {
      throw new IllegalStateException("A Discord leaderboard role cannot be a manual rule");
    }
    if (client.getGuildById(snapshot.guildId()) == null) {
      throw new IllegalStateException("Configured Discord guild unavailable");
    }
    this.profiles.select(snapshot.guildId());
    state.save(this.file);
    this.rooms.select(snapshot.guildId(), response);
    boolean failed = false;
    for (String id : state.guildIds()) {
      if (!this.current(client, revision)) {
        return;
      }
      var guild = client.getGuildById(id);
      if (guild == null) {
        failed = true;
        continue;
      }
      boolean registered = true;
      try {
        var commands = DiscordAssignments.await(guild.retrieveCommands());
        this.profiles.register(guild, commands);
        DiscordRoomCommands.register(guild, commands, this.rooms.enabled(id));
      } catch (RuntimeException error) {
        registered = false;
        failed = true;
      }
      if (!client.getGatewayIntents().contains(GatewayIntent.GUILD_MEMBERS)) {
        // A missing privileged intent must not affect login messages or cause revocations from an incomplete cache.
        continue;
      }
      var catalog = awards.available() && !id.equals(snapshot.guildId()) ? DiscordTopRoles.EMPTY : awards;
      if (this.apply(guild, state, snapshot, catalog, revision)) {
        if (registered && !id.equals(snapshot.guildId())) {
          state.removeIfEmpty(id);
        }
      } else {
        failed = true;
      }
    }
    if (this.current(client, revision)) {
      state.save(this.file);
      if (failed) {
        throw new IllegalStateException("Incomplete Discord synchronization");
      }
    }
  }

  private boolean apply(Guild guild, DiscordState state, DiscordSnapshot snapshot, DiscordTopRoles catalog, long revision) throws IOException {
    boolean complete;
    var client = guild.getJDA();
    try {
      var progress = DiscordRoleCatalog.reconcile(guild, catalog, state, this.file,
          () -> this.current(client, revision) && client.getGuildById(guild.getId()) == guild);
      if (progress == DiscordRoleCatalog.Progress.MORE) {
        this.requested.set(true);
      }
      complete = progress != DiscordRoleCatalog.Progress.BLOCKED;
    } catch (RuntimeException failure) {
      // A Discord outage must neither remove existing awards nor prevent unrelated nickname and privilege changes.
      catalog = DiscordTopRoles.UNAVAILABLE;
      complete = false;
    }
    if (!this.current(client, revision) || client.getGuildById(guild.getId()) != guild) {
      return false;
    }
    if (catalog.available() && !guild.isLoaded()) {
      return false;
    }
    var tracked = state.members(guild.getId());
    var changes = DiscordAssignments.prepare(guild, tracked, snapshot, catalog.grants(state.topRoles(guild.getId())));
    if (!this.current(client, revision)) {
      return false;
    }
    if (changes.isEmpty()) {
      return complete;
    }
    // Record ownership before the first remote mutation. An interrupted batch can then undo even an unacknowledged grant.
    state.save(this.file);
    for (var change : changes) {
      if (!this.current(guild.getJDA(), revision)) {
        return false;
      }
      try {
        if (change.apply(() -> this.current(client, revision) && client.getGuildById(guild.getId()) == guild)) {
          change.commit(tracked);
        } else {
          complete = false;
        }
      } catch (RuntimeException error) {
        complete = false;
      }
    }
    return complete;
  }

  private boolean current(JDA client, long revision) {
    return !this.worker.isShutdown() && this.generation.get() == revision && this.connection.get() == client;
  }

  @Override
  public void close() {
    this.worker.shutdownNow();
    this.rooms.close();
    this.profiles.close();
    if (this.attached != null) {
      this.attached.removeEventListener(this.profiles, this.rooms, this.rooms.commands(), this.rooms.controls());
    }
  }
}
