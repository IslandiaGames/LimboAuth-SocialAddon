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

import java.util.List;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import net.dv8tion.jda.api.events.interaction.ModalInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.interaction.component.EntitySelectInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.callbacks.IReplyCallback;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.selections.EntitySelectMenu;
import net.dv8tion.jda.api.interactions.components.text.TextInput;
import net.dv8tion.jda.api.interactions.components.text.TextInputStyle;
import net.dv8tion.jda.api.interactions.modals.Modal;
import net.elytrium.limboauth.socialaddon.DiscordRoomCommands.Request;
import org.jetbrains.annotations.NotNull;

final class DiscordRoomControls extends ListenerAdapter {

  private static final String PREFIX = "islandia:room:";
  private static final Set<String> MEMBERS = Set.of("allow", "deny", "transfer", "kick");
  private static final Set<String> DIRECT = Set.of("lock", "unlock", "hide", "show");
  private static final Set<String> FORMS = Set.of("name", "limit");
  private final Consumer<Request> handler;
  private final BiPredicate<String, String> owns;
  private final PanelMatch panel;

  @FunctionalInterface
  interface PanelMatch {
    boolean matches(String guildId, String channelId, String messageId);
  }

  private record Selection(String action, String room, String owner, String message) {

    String id() {
      return PREFIX + this.action + ":" + this.room + ":" + this.owner + ":" + this.message;
    }
  }

  DiscordRoomControls(Consumer<Request> handler, BiPredicate<String, String> owns, PanelMatch panel) {
    this.handler = handler;
    this.owns = owns;
    this.panel = panel;
  }

  static List<ActionRow> rows() {
    return List.of(
        ActionRow.of(Button.primary(PREFIX + "name", "Название"), Button.primary(PREFIX + "limit", "Лимит")),
        ActionRow.of(Button.secondary(PREFIX + "lock", "Закрыть"), Button.secondary(PREFIX + "unlock", "Открыть"),
            Button.secondary(PREFIX + "hide", "Скрыть"), Button.secondary(PREFIX + "show", "Показать")),
        ActionRow.of(Button.success(PREFIX + "allow", "Разрешить"), Button.danger(PREFIX + "deny", "Запретить"),
            Button.primary(PREFIX + "transfer", "Передать"), Button.danger(PREFIX + "kick", "Выгнать")));
  }

  @Override
  public void onButtonInteraction(@NotNull ButtonInteractionEvent event) {
    String id = event.getComponentId();
    if (!id.startsWith(PREFIX) || event.getGuild() == null || event.getMember() == null) {
      return;
    }
    String action = id.substring(PREFIX.length());
    var selection = new Selection(action, room(event), event.getMember().getId(), event.getMessageId());
    if (!this.authorized(event, selection)) {
      return;
    }
    if (FORMS.contains(action)) {
      boolean name = "name".equals(action);
      var field = TextInput.create("value", name ? "Новое название" : "От 1 до 99, 0 — без ограничений", TextInputStyle.SHORT)
          .setRequiredRange(1, name ? 100 : 2).build();
      event.replyModal(Modal.create(selection.id(), name ? "Название комнаты" : "Лимит участников").addActionRow(field).build()).queue();
    } else if (MEMBERS.contains(action)) {
      String prompt = switch (action) {
        case "allow" -> "Кому разрешить вход в комнату?";
        case "deny" -> "Кому запретить вход и отключить от комнаты?";
        case "transfer" -> "Кому из участников комнаты передать управление?";
        default -> "Кого отключить от комнаты?";
      };
      var menu = EntitySelectMenu.create(selection.id(), EntitySelectMenu.SelectTarget.USER).setRequiredRange(1, 1).build();
      event.reply(prompt).setEphemeral(true).setComponents(ActionRow.of(menu)).queue();
    } else if (DIRECT.contains(action)) {
      this.submit(event, selection, "", 0, "");
    } else {
      reject(event);
    }
  }

  @Override
  public void onEntitySelectInteraction(@NotNull EntitySelectInteractionEvent event) {
    var selection = this.resume(event, event.getComponentId(), MEMBERS);
    if (selection != null) {
      var values = event.getValues();
      if (values.size() != 1) {
        reject(event);
        return;
      }
      this.submit(event, selection, "", 0, values.get(0).getId());
    }
  }

  @Override
  public void onModalInteraction(@NotNull ModalInteractionEvent event) {
    var selection = this.resume(event, event.getModalId(), FORMS);
    if (selection == null) {
      return;
    }
    var value = event.getValue("value");
    String raw = value == null ? "" : value.getAsString();
    if ("name".equals(selection.action())) {
      if (!DiscordRoomCommands.validName(raw)) {
        event.reply("Введите название от 1 до 100 символов без упоминаний и управляющих символов.").setEphemeral(true).queue();
        return;
      }
      this.submit(event, selection, raw.strip(), 0, "");
    } else if (raw.matches("[0-9]{1,2}")) {
      this.submit(event, selection, "", Integer.parseInt(raw), "");
    } else {
      event.reply("Укажите число от 0 до 99. Ноль снимает лимит.").setEphemeral(true).queue();
    }
  }

  private static String room(IReplyCallback event) {
    var state = event.getMember().getVoiceState();
    var channel = state == null ? null : state.getChannel();
    return channel == null ? "" : channel.getId();
  }

  // A modal or a private picker can remain open after a move, a transfer or a panel replacement.
  private Selection resume(IReplyCallback event, String id, Set<String> actions) {
    if (!id.startsWith(PREFIX) || event.getGuild() == null || event.getMember() == null) {
      return null;
    }
    var parts = id.substring(PREFIX.length()).split(":", -1);
    if (parts.length != 4 || !actions.contains(parts[0])) {
      reject(event);
      return null;
    }
    var selection = new Selection(parts[0], parts[1], parts[2], parts[3]);
    return this.authorized(event, selection) ? selection : null;
  }

  private boolean authorized(IReplyCallback event, Selection selection) {
    if (!this.panel.matches(event.getGuild().getId(), event.getChannelId(), selection.message())) {
      reject(event);
      return false;
    }
    if (selection.room().isEmpty() || !selection.owner().equals(event.getMember().getId()) || !selection.room().equals(room(event))
        || !this.owns.test(selection.room(), selection.owner())) {
      event.reply("Управлять комнатой может только её владелец, пока он находится в ней.").setEphemeral(true).queue();
      return false;
    }
    return true;
  }

  private static void reject(IReplyCallback event) {
    event.reply("Откройте актуальную панель управления и повторите действие.").setEphemeral(true).queue();
  }

  private void submit(IReplyCallback event, Selection selection, String name, int limit, String target) {
    var guild = event.getGuild();
    var member = event.getMember();
    String channel = event.getChannelId();
    event.deferReply(true).queue(hook -> this.handler.accept(new Request(guild, member, selection.room(), selection.action(), name, limit,
        target, message -> hook.editOriginal(message).queue(), () -> this.panel.matches(guild.getId(), channel, selection.message()))));
  }
}
