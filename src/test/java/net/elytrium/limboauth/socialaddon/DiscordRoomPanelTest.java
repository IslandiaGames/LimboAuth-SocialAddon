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
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.Permission;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Icon;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Message;
import net.dv8tion.jda.api.entities.MessageHistory;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.concrete.PrivateChannel;
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel;
import net.dv8tion.jda.api.entities.emoji.ApplicationEmoji;
import net.dv8tion.jda.api.exceptions.ErrorResponseException;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.requests.ErrorResponse;
import net.dv8tion.jda.api.requests.RestAction;
import net.dv8tion.jda.api.requests.restaction.AuditableRestAction;
import net.dv8tion.jda.api.requests.restaction.CacheRestAction;
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction;
import net.dv8tion.jda.api.requests.restaction.MessageEditAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;

class DiscordRoomPanelTest {

  private final JDA client = mock(JDA.class);
  private final Guild guild = mock(Guild.class);
  private final TextChannel channel = mock(TextChannel.class);
  private final Member bot = mock(Member.class);
  private final MessageHistory history = mock(MessageHistory.class);
  private final Message message = mock(Message.class);
  private final MessageCreateAction send = mock(MessageCreateAction.class, RETURNS_SELF);
  private Path file;
  private DiscordPanelMessages messages;

  @BeforeEach
  void prepare(@TempDir Path directory) {
    this.file = directory.resolve("room-panel.json");
    this.messages = new DiscordPanelMessages(this.file);
    when(this.client.getGuildById("10")).thenReturn(this.guild);
    when(this.guild.getId()).thenReturn("10");
    when(this.guild.getTextChannels()).thenReturn(List.of(this.channel));
    when(this.guild.getTextChannelById("20")).thenReturn(this.channel);
    when(this.client.getTextChannelById("20")).thenReturn(this.channel);
    when(this.guild.getSelfMember()).thenReturn(this.bot);
    when(this.bot.getId()).thenReturn("90");
    when(this.bot.hasPermission(this.channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_HISTORY)).thenReturn(true);
    when(this.bot.hasPermission(this.channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY)).thenReturn(true);
    when(this.channel.getId()).thenReturn("20");
    when(this.channel.getGuild()).thenReturn(this.guild);
    when(this.channel.getName()).thenReturn("управление");
    when(this.channel.getHistory()).thenReturn(this.history);
    RestAction<List<Message>> empty = result(List.of());
    when(this.history.retrievePast(100)).thenReturn(empty);
    var author = mock(User.class);
    when(author.getId()).thenReturn("90");
    when(this.message.getAuthor()).thenReturn(author);
    when(this.message.getChannelId()).thenReturn("20");
    when(this.message.getId()).thenReturn("30");
    var rows = DiscordPanelView.render("70", Map.of(), false).rows();
    when(this.message.getActionRows()).thenReturn(rows);
    when(this.message.getButtons()).thenReturn(rows.stream().flatMap(row -> row.getButtons().stream()).toList());
    when(this.channel.sendMessage(anyString())).thenAnswer(invocation -> {
      String text = invocation.getArgument(0);
      when(this.message.getContentRaw()).thenReturn(text);
      return this.send;
    });
    when(this.send.submit()).thenReturn(CompletableFuture.completedFuture(this.message));
    doReturn(result(this.message)).when(this.channel).retrieveMessageById("30");
  }

  @Test
  void rich_panel_updates_the_same_post_when_the_voice_lobby_changes_and_preserves_receipts() throws IOException {
    var self = mock(SelfUser.class);
    when(this.channel.getJDA()).thenReturn(this.client);
    when(this.client.getSelfUser()).thenReturn(self);
    when(self.getId()).thenReturn("90");
    when(this.bot.hasPermission(this.channel, Permission.MESSAGE_EMBED_LINKS)).thenReturn(true);
    var unavailable = result(List.<ApplicationEmoji>of());
    when(unavailable.submit()).thenReturn(CompletableFuture.failedFuture(new IOException()));
    when(this.client.retrieveApplicationEmojis()).thenReturn(unavailable);
    when(this.channel.sendMessageEmbeds(anyCollection())).thenReturn(this.send);
    var view = DiscordPanelView.render("70", Map.of(), true);
    when(this.message.getContentRaw()).thenReturn("");
    when(this.message.getEmbeds()).thenReturn(view.embeds());
    assertThat(this.messages.ensure(this.channel, "70", () -> true)).isEqualTo("30");
    verify(this.channel).sendMessageEmbeds(view.embeds());
    verify(this.send).setAllowedMentions(Set.of());
    assertThat(this.messages.ensure(this.channel, "70", () -> true)).isEqualTo("30");
    verify(this.message, never()).editMessageEmbeds(anyCollection());
    var edit = mock(MessageEditAction.class, RETURNS_SELF);
    when(edit.submit()).thenReturn(CompletableFuture.completedFuture(this.message));
    when(this.message.editMessageEmbeds(anyCollection())).thenReturn(edit);
    assertThat(this.messages.ensure(this.channel, "71", () -> true)).isEqualTo("30");
    verify(this.message).editMessageEmbeds(DiscordPanelView.render("71", Map.of(), true).embeds());
    verify(edit).setContent("");
    verify(edit).setAllowedMentions(Set.of());
    verify(this.send).submit();
    verify(this.client).retrieveApplicationEmojis();
    verify(this.client, never()).createApplicationEmoji(anyString(), any(Icon.class));
  }

  @Test
  void reuse_message_after_restart_and_refresh_outdated_copy_without_posting() throws IOException {
    assertThat(this.messages.ensure(this.channel, "70", () -> true)).isEqualTo("30");
    var restarted = new DiscordPanelMessages(this.file);
    assertThat(restarted.ensure(this.channel, "70", () -> true)).isEqualTo("30");
    verify(this.message, never()).editMessage(anyString());
    var edit = mock(MessageEditAction.class, RETURNS_SELF);
    when(edit.submit()).thenReturn(CompletableFuture.completedFuture(this.message));
    when(this.message.editMessage(anyString())).thenReturn(edit);
    when(this.message.getContentRaw()).thenReturn("Предыдущая версия");

    assertThat(restarted.ensure(this.channel, "70", () -> true)).isEqualTo("30");
    verify(this.send).submit();
    verify(this.send).setAllowedMentions(Set.of());
    verify(this.send).setComponents(DiscordPanelView.render("70", Map.of(), false).rows());
    verify(edit).submit();
    verify(this.history).retrievePast(100);
  }

  @Test
  void replace_deleted_message_only_after_confirmed_unknown_message() throws IOException {
    this.messages.ensure(this.channel, "70", () -> true);
    var error = mock(ErrorResponseException.class);
    when(error.getErrorResponse()).thenReturn(ErrorResponse.UNKNOWN_MESSAGE);
    RestAction<Message> lookup = result(this.message);
    when(lookup.submit()).thenReturn(CompletableFuture.failedFuture(new IOException()))
        .thenReturn(CompletableFuture.failedFuture(error));
    when(this.channel.retrieveMessageById("30")).thenReturn(lookup);

    assertThatThrownBy(() -> this.messages.ensure(this.channel, "70", () -> true)).isInstanceOf(IllegalStateException.class);
    verify(this.send).submit();
    when(this.message.getId()).thenReturn("31");
    assertThat(this.messages.ensure(this.channel, "70", () -> true)).isEqualTo("31");
    verify(this.send, times(2)).submit();
  }

  @Test
  void reuse_saved_nonce_when_discord_loses_the_send_response() throws IOException {
    when(this.send.submit()).thenReturn(CompletableFuture.failedFuture(new IOException()))
        .thenReturn(CompletableFuture.completedFuture(this.message));
    assertThatThrownBy(() -> this.messages.ensure(this.channel, "70", () -> true)).isInstanceOf(IllegalStateException.class);

    assertThat(new DiscordPanelMessages(this.file).ensure(this.channel, "70", () -> true)).isEqualTo("30");
    var nonces = ArgumentCaptor.forClass(String.class);
    verify(this.send, times(2)).setNonce(nonces.capture());
    assertThat(nonces.getAllValues()).containsOnly(nonces.getValue());
    assertThat(nonces.getValue()).isNotBlank();
  }

  @Test
  void search_older_history_before_posting_and_ignore_unrelated_messages() throws IOException {
    var other = mock(Message.class);
    when(other.getId()).thenReturn("40");
    when(other.getChannelId()).thenReturn("20");
    doReturn(this.message.getAuthor()).when(other).getAuthor();
    var recent = result(Collections.nCopies(100, other));
    when(this.history.retrievePast(100)).thenReturn(recent);
    var previous = mock(MessageHistory.class);
    when(previous.getRetrievedHistory()).thenReturn(List.of(this.message));
    var page = mock(MessageHistory.MessageRetrieveAction.class, RETURNS_SELF);
    when(page.submit()).thenReturn(CompletableFuture.completedFuture(previous));
    when(this.channel.getHistoryBefore("40", 100)).thenReturn(page);
    var edit = mock(MessageEditAction.class, RETURNS_SELF);
    when(edit.submit()).thenReturn(CompletableFuture.completedFuture(this.message));
    when(this.message.editMessage(anyString())).thenReturn(edit);

    assertThat(this.messages.ensure(this.channel, "70", () -> true)).isEmpty();
    assertThat(this.messages.ensure(this.channel, "70", () -> true)).isEqualTo("30");
    verify(this.send, never()).submit();
    verify(other, never()).delete();
    verify(other, never()).editMessage(anyString());
    verify(edit).submit();
  }

  @Test
  void do_not_overwrite_a_damaged_receipt_or_publish_another_panel() throws IOException {
    String invalid = """
        {"channels":{"20":{"id":"30","nonce":"31"}}}
        """;
    Files.writeString(this.file, invalid);

    assertThatThrownBy(() -> this.messages.ensure(this.channel, "70", () -> true)).isInstanceOf(IOException.class);
    assertThat(Files.readString(this.file)).isEqualTo(invalid);
    verify(this.channel, never()).sendMessage(anyString());
    verify(this.channel, never()).retrieveMessageById(anyString());
  }

  @Test
  void discard_in_flight_history_after_disabling_and_reenabling_the_same_channel() {
    var pending = new CompletableFuture<List<Message>>();
    RestAction<List<Message>> lookup = result(List.of());
    when(lookup.submit()).thenReturn(pending);
    when(this.history.retrievePast(100)).thenReturn(lookup);

    try (var panel = new DiscordRoomPanel(() -> this.client, this.file)) {
      panel.select("10", "20", "70");
      await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> verify(lookup).submit());
      panel.select("10", "", "");
      panel.select("10", "20", "70");
      pending.complete(List.of());

      await().atMost(5, TimeUnit.SECONDS).until(() -> panel.matches("10", "20", "30"));
      verify(lookup, times(2)).submit();
      verify(this.send).submit();
    }
  }

  @Test
  void do_not_delete_a_foreign_message_even_if_it_has_the_same_buttons_and_saved_id() throws IOException {
    this.messages.ensure(this.channel, "70", () -> true);
    when(this.message.getAuthor().getId()).thenReturn("91");

    this.messages.retire(this.client, "", () -> true);
    verify(this.message, never()).delete();
  }

  @Test
  @SuppressWarnings("unchecked")
  void require_channel_permissions_and_revoke_old_clicks_immediately_when_disabled() {
    var deletion = (AuditableRestAction<Void>) mock(AuditableRestAction.class, RETURNS_SELF);
    when(deletion.submit()).thenReturn(CompletableFuture.completedFuture(null));
    when(this.message.delete()).thenReturn(deletion);
    try (var panel = new DiscordRoomPanel(() -> this.client, this.file)) {
      assertThat(panel.channels("10")).containsExactly(new DiscordVoiceRooms.Option("20", "управление", "", true));
      panel.select("10", "20", "70");
      await().atMost(5, TimeUnit.SECONDS).until(() -> panel.matches("10", "20", "30"));
      assertThat(panel.matches("11", "20", "30")).isFalse();
      assertThat(panel.matches("10", "21", "30")).isFalse();
      assertThat(panel.matches("10", "20", "31")).isFalse();
      when(this.bot.hasPermission(this.channel, Permission.VIEW_CHANNEL, Permission.MESSAGE_SEND, Permission.MESSAGE_HISTORY)).thenReturn(false);
      assertThat(panel.channels("10")).containsExactly(new DiscordVoiceRooms.Option("20", "управление", "", false));

      panel.select("10", "", "");
      assertThat(panel.matches("10", "20", "30")).isFalse();
      await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> verify(deletion).submit());
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void deliver_a_private_jump_link_without_public_fallback_when_direct_messages_are_closed() {
    var owner = mock(Member.class);
    var user = mock(User.class);
    var dm = mock(PrivateChannel.class);
    var open = (CacheRestAction<PrivateChannel>) mock(CacheRestAction.class, RETURNS_SELF);
    var direct = mock(MessageCreateAction.class, RETURNS_SELF);
    when(owner.getGuild()).thenReturn(this.guild);
    when(owner.getUser()).thenReturn(user);
    when(user.openPrivateChannel()).thenReturn(open);
    when(open.submit()).thenReturn(CompletableFuture.completedFuture(dm));
    when(dm.sendMessage(anyString())).thenReturn(direct);
    when(direct.submit()).thenReturn(CompletableFuture.failedFuture(new IllegalStateException()));

    try (var panel = new DiscordRoomPanel(() -> this.client, this.file)) {
      panel.select("10", "20", "70");
      var stillOwner = new AtomicBoolean(true);
      panel.notifyOwner(owner, "50", stillOwner::get);
      await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> verify(direct).submit());
      var row = ArgumentCaptor.forClass(ActionRow.class);
      verify(direct).setComponents(row.capture());
      verify(direct).setAllowedMentions(Set.of());
      var check = ArgumentCaptor.forClass(BooleanSupplier.class);
      verify(direct).addCheck(check.capture());
      assertThat(check.getValue().getAsBoolean()).isTrue();
      stillOwner.set(false);
      assertThat(check.getValue().getAsBoolean()).isFalse();
      assertThat(row.getValue().getButtons().get(0).getUrl()).isEqualTo("https://discord.com/channels/10/20/30");
      verify(this.channel).sendMessage(anyString());
    }
  }

  @SuppressWarnings("unchecked")
  private static <T> RestAction<T> result(T value) {
    RestAction<T> action = mock(RestAction.class, RETURNS_SELF);
    when(action.submit()).thenReturn(CompletableFuture.completedFuture(value));
    return action;
  }
}
