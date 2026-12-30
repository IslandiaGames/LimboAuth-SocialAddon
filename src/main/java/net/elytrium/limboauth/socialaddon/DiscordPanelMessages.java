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

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.requests.ErrorResponse;

// The panel worker serializes all reads, sends and changes to this registry.
final class DiscordPanelMessages {

  private static final int PAGE_SIZE = 100;
  private final Path file;
  private final DiscordPanelIcons icons = new DiscordPanelIcons(Clock.systemUTC());
  private final Map<String, String> cursors = new HashMap<>();
  private Map<String, Entry> entries;

  private record Entry(String id, String nonce) {

    boolean valid() {
      return this.id != null && this.nonce != null
          && (this.id.isEmpty() ? this.nonce.matches("[0-9]{1,20}") : this.nonce.isEmpty() && validId(this.id));
    }
  }

  private record Registry(Map<String, Entry> channels) { }

  DiscordPanelMessages(Path file) {
    this.file = file;
  }

  String ensure(TextChannel channel, String lobbyId, BooleanSupplier current) throws IOException {
    this.load();
    String key = channel.getId();
    var saved = this.entries.get(key);
    var message = this.find(channel, saved, current);
    if (!current.getAsBoolean() || this.cursors.containsKey(key)) {
      return "";
    }
    boolean rich = channel.getGuild().getSelfMember().hasPermission(channel, Permission.MESSAGE_EMBED_LINKS);
    var view = DiscordPanelView.render(lobbyId, rich ? this.icons.resolve(channel.getJDA(), current) : Map.of(), rich);
    if (!current.getAsBoolean()) {
      return "";
    }
    if (message == null) {
      // Save the nonce before sending. Discord can accept a send even if its acknowledgement is lost.
      if (saved == null || !saved.id().isEmpty()) {
        saved = new Entry("", Long.toUnsignedString(ThreadLocalRandom.current().nextLong()));
        this.store(key, saved);
      }
      var send = rich ? channel.sendMessageEmbeds(view.embeds()) : channel.sendMessage(view.text());
      message = await(send.setComponents(view.rows()).setAllowedMentions(Set.of()).setNonce(saved.nonce()).addCheck(current));
    } else if (!view.text().equals(message.getContentRaw()) || !view.embeds().equals(message.getEmbeds())
        || !view.rows().equals(message.getActionRows())) {
      var edit = rich ? message.editMessageEmbeds(view.embeds()).setContent("") : message.editMessage(view.text()).setEmbeds(view.embeds());
      await(edit.setComponents(view.rows()).setAllowedMentions(Set.of()).addCheck(current));
    }
    if (saved == null || !saved.id().equals(message.getId())) {
      this.store(key, new Entry(message.getId(), ""));
    }
    return message.getId();
  }

  void retire(JDA client, String selected, BooleanSupplier current) throws IOException {
    this.load();
    for (var key : Set.copyOf(this.entries.keySet())) {
      if (key.equals(selected) || !current.getAsBoolean()) {
        continue;
      }
      var old = client.getTextChannelById(key);
      if (old == null || !old.getGuild().getSelfMember().hasPermission(old, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)) {
        continue;
      }
      var saved = this.entries.get(key);
      var message = saved.id().isEmpty() ? this.find(old, saved, current) : retrieve(old, saved.id());
      if (this.cursors.containsKey(key)) {
        continue;
      }
      if (message != null) {
        await(message.delete().addCheck(current));
      }
      this.store(key, null);
    }
  }

  private Message find(TextChannel channel, Entry saved, BooleanSupplier current) {
    String key = channel.getId();
    String cursor = this.cursors.get(key);
    if (cursor == null && saved != null && !saved.id().isEmpty()) {
      var existing = retrieve(channel, saved.id());
      if (existing != null) {
        return existing;
      }
    }
    // Search one page per sweep after a restart without a receipt. Do not retain other users' messages.
    var page = cursor == null ? await(channel.getHistory().retrievePast(PAGE_SIZE))
        : await(channel.getHistoryBefore(cursor, PAGE_SIZE)).getRetrievedHistory();
    Message found = null;
    for (var item : page) {
      if (ours(channel, item)) {
        if (found == null) {
          found = item;
        } else {
          await(item.delete().addCheck(current));
        }
      }
    }
    if (found == null && page.size() == PAGE_SIZE) {
      this.cursors.put(key, page.get(page.size() - 1).getId());
    } else {
      this.cursors.remove(key);
    }
    return found;
  }

  private static Message retrieve(TextChannel channel, String id) {
    try {
      var message = await(channel.retrieveMessageById(id));
      return ours(channel, message) ? message : null;
    } catch (IllegalStateException failure) {
      // Never replace a message just because the network or permission check failed.
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof ErrorResponseException error && error.getErrorResponse() == ErrorResponse.UNKNOWN_MESSAGE) {
          return null;
        }
      }
      throw failure;
    }
  }

  private static boolean ours(TextChannel channel, Message message) {
    return channel.getId().equals(message.getChannelId()) && !message.isWebhookMessage()
        && channel.getGuild().getSelfMember().getId().equals(message.getAuthor().getId())
        && message.getButtons().stream().anyMatch(button -> "islandia:room:name".equals(button.getId()))
        && message.getButtons().stream().anyMatch(button -> "islandia:room:limit".equals(button.getId()));
  }

  private void load() throws IOException {
    if (this.entries != null) {
      return;
    }
    if (Files.notExists(this.file)) {
      this.entries = Map.of();
      return;
    }
    try (var reader = Files.newBufferedReader(this.file)) {
      var registry = new Gson().fromJson(reader, Registry.class);
      if (registry == null || registry.channels() == null) {
        throw new IOException("Invalid Discord panel registry");
      }
      for (var entry : registry.channels().entrySet()) {
        if (!validId(entry.getKey()) || entry.getValue() == null || !entry.getValue().valid()) {
          throw new IOException("Invalid Discord panel receipt");
        }
      }
      this.entries = Map.copyOf(registry.channels());
    } catch (JsonParseException | NumberFormatException error) {
      throw new IOException("Invalid Discord panel registry", error);
    }
  }

  private static boolean validId(String id) {
    return id != null && id.matches("[1-9][0-9]{0,19}") && Long.parseUnsignedLong(id) != 0;
  }

  private void store(String key, Entry entry) throws IOException {
    var updated = new HashMap<>(this.entries);
    if (entry == null) {
      updated.remove(key);
    } else {
      updated.put(key, entry);
    }
    DiscordState.write(this.file, new Registry(updated));
    this.entries = updated;
  }
}
