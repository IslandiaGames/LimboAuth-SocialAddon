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
import java.util.Map;
import java.util.stream.Collectors;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.entities.emoji.Emoji;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;

record DiscordPanelView(String text, List<MessageEmbed> embeds, List<ActionRow> rows) {

  private static final int ACCENT = 0x9186E8;
  private static final String TITLE = "Приватные комнаты";
  private static final String FOOTER = "Управление доступно только владельцу комнаты.";
  private static final List<Control> ROOM = List.of(Control.NAME, Control.LIMIT, Control.ENTRY, Control.VISIBILITY);
  private static final List<Control> MEMBERS = List.of(Control.ALLOW, Control.DENY, Control.KICK, Control.TRANSFER);

  enum Control {
    NAME("name", "Название", "Изменить название комнаты", "✏️"),
    LIMIT("limit", "Лимит", "Установить лимит участников", "👥"),
    ENTRY("entry", "Вход", "Открыть или закрыть вход", "🔒"),
    VISIBILITY("visibility", "Видимость", "Скрыть или показать комнату", "👁️"),
    ALLOW("allow", "Разрешить", "Предоставить доступ", "✅"),
    DENY("deny", "Запретить", "Запретить вход", "🚫"),
    KICK("kick", "Выгнать", "Отключить участника", "🚪"),
    TRANSFER("transfer", "Передать", "Передать права владельца", "👑");

    private final String action;
    private final String label;
    private final String description;
    private final Emoji fallback;

    Control(String action, String label, String description, String fallback) {
      this.action = action;
      this.label = label;
      this.description = description;
      this.fallback = Emoji.fromUnicode(fallback);
    }

    String asset() {
      return "/discord/rooms/" + this.action + ".png";
    }

    String emojiName() {
      return "islandia_room_" + this.action;
    }

    private Button button(Map<Control, Emoji> icons, boolean labeled) {
      var icon = icons.getOrDefault(this, this.fallback);
      String id = DiscordRoomControls.PREFIX + this.action;
      return labeled ? Button.secondary(id, this.label).withEmoji(icon) : Button.secondary(id, icon);
    }

    private String item(Map<Control, Emoji> icons) {
      return icons.getOrDefault(this, this.fallback).getFormatted() + " **" + this.label + "**\n" + this.description;
    }
  }

  static DiscordPanelView render(String lobby, Map<Control, Emoji> icons, boolean rich) {
    var rows = List.of(ActionRow.of(ROOM.stream().map(control -> control.button(icons, true)).toList()),
        ActionRow.of(MEMBERS.stream().map(control -> control.button(icons, false)).toList()));
    String intro = "Создайте собственную голосовую комнату, присоединившись к каналу <#" + lobby + ">.";
    String room = ROOM.stream().map(control -> control.item(icons)).collect(Collectors.joining("\n\n"));
    String members = MEMBERS.stream().map(control -> control.item(icons)).collect(Collectors.joining("\n\n"));
    if (!rich) {
      String text = "## " + TITLE + "\n" + intro + "\n### Комната\n" + room + "\n### Участники\n" + members + "\n\n" + FOOTER;
      return new DiscordPanelView(text, List.of(), rows);
    }
    var embed = new EmbedBuilder().setColor(ACCENT).setTitle(TITLE).setDescription(intro)
        .addField("Комната", room, true).addField("Участники", members, true).setFooter(FOOTER).build();
    return new DiscordPanelView("", List.of(embed), rows);
  }
}
