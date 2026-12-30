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

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class DiscordRoomPanel implements AutoCloseable {

  private static final Logger LOGGER = LoggerFactory.getLogger(DiscordRoomPanel.class);
  private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(64), task -> {
    Thread thread = new Thread(task, "discord-room-panel");
    thread.setDaemon(true);
    return thread;
  });
  private final Supplier<JDA> connection;
  private final DiscordPanelMessages messages;
  private volatile Target selected;
  private volatile Published published;

  private record Target(String guildId, String channelId, String lobbyId) { }

  private record Published(Target target, String messageId) { }

  DiscordRoomPanel(Supplier<JDA> connection, Path file) {
    this.connection = connection;
    this.messages = new DiscordPanelMessages(file);
  }

  List<DiscordVoiceRooms.Option> channels(String guildId) {
    var client = this.connection.get();
    if (client == null) {
      throw new IllegalStateException("Discord unavailable");
    }
    var guild = client.getGuildById(guildId);
    if (guild == null) {
      throw new IllegalArgumentException("Unknown Discord guild");
    }
    return guild.getTextChannels().stream().map(channel -> {
      var category = channel.getParentCategory();
      return new DiscordVoiceRooms.Option(channel.getId(), channel.getName(), category == null ? "" : category.getName(), available(channel));
    }).toList();
  }

  private static boolean available(TextChannel channel) {
    return channel.getGuild().getSelfMember().hasPermission(channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY);
  }

  void select(String guildId, String panelChannelId, String lobbyId) {
    var target = new Target(guildId, panelChannelId, lobbyId);
    if (!target.equals(this.selected)) {
      this.selected = target;
      this.maintain();
    }
  }

  boolean matches(String guildId, String channelId, String messageId) {
    var active = this.published;
    return active != null && active.target() == this.selected && active.target().guildId().equals(guildId)
        && active.target().channelId().equals(channelId) && active.messageId().equals(messageId);
  }

  void maintain() {
    var target = this.selected;
    // Before the first Staff snapshot a stored message might still be the active panel.
    if (target != null) {
      this.submit(() -> this.reconcile(target));
    }
  }

  private boolean current(Target target, JDA client) {
    return target == this.selected && client == this.connection.get() && !this.worker.isShutdown();
  }

  private void reconcile(Target target) throws IOException {
    var client = this.connection.get();
    if (client == null || !this.current(target, client)) {
      return;
    }
    if (!target.channelId().isEmpty()) {
      var guild = client.getGuildById(target.guildId());
      var channel = guild == null ? null : guild.getTextChannelById(target.channelId());
      if (channel != null && available(channel)) {
        var id = this.messages.ensure(channel, target.lobbyId(), () -> this.current(target, client));
        if (this.current(target, client)) {
          this.published = id.isEmpty() ? null : new Published(target, id);
        }
      } else {
        this.published = null;
      }
    }
    this.messages.retire(client, target.channelId(), () -> this.current(target, client));
  }

  void notifyOwner(Member owner, String roomId, BooleanSupplier stillOwner) {
    var target = this.selected;
    if (target == null || target.channelId().isEmpty()) {
      return;
    }
    // Queue behind initial publication, then send privately without blocking room creation or cleanup.
    this.submit(() -> {
      var active = this.published;
      if (target != this.selected || active == null || active.target() != target || !owner.getGuild().getId().equals(target.guildId())
          || !stillOwner.getAsBoolean()) {
        return;
      }
      String url = "https://discord.com/channels/" + target.guildId() + "/" + target.channelId() + "/" + active.messageId();
      String text = "Вы владелец голосовой комнаты <#" + roomId + ">. Пока вы в ней, управлять комнатой можно с панели или командой `/room`.";
      owner.getUser().openPrivateChannel().timeout(12, TimeUnit.SECONDS).submit()
          .thenCompose(dm -> dm.sendMessage(text).setAllowedMentions(Set.of()).setComponents(ActionRow.of(Button.link(url, "Перейти к панели")))
              .addCheck(() -> this.selected == target && active.equals(this.published) && stillOwner.getAsBoolean())
              .timeout(12, TimeUnit.SECONDS).submit())
          .exceptionally(error -> {
            LOGGER.debug("Discord panel direct message unavailable");
            return null;
          });
    });
  }

  private void submit(Task task) {
    try {
      this.worker.execute(() -> {
        try {
          task.run();
        } catch (IOException | RuntimeException error) {
          if (!this.worker.isShutdown()) {
            LOGGER.warn("Discord room panel operation failed reason={}", error.getClass().getSimpleName());
          }
        }
      });
    } catch (RejectedExecutionException rejected) {
      if (!this.worker.isShutdown()) {
        LOGGER.warn("Discord room panel queue is full");
      }
    }
  }

  @FunctionalInterface
  private interface Task {
    void run() throws IOException;
  }

  @Override
  public void close() {
    this.selected = null;
    this.worker.shutdownNow();
  }
}
