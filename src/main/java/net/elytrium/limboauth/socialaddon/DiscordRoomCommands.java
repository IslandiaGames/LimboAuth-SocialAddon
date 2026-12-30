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

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.events.interaction.command.SlashCommandInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionContextType;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.OptionType;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.dv8tion.jda.api.interactions.commands.build.OptionData;
import net.dv8tion.jda.api.interactions.commands.build.SlashCommandData;
import net.dv8tion.jda.api.interactions.commands.build.SubcommandData;
import org.jetbrains.annotations.NotNull;

final class DiscordRoomCommands extends ListenerAdapter {

  private static final String COMMAND = "room";
  private static final String RETRY = "Не удалось выполнить команду. Попробуйте ещё раз.";
  private static final Pattern UNSAFE_NAME = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}@]|<#");
  private static final int MAX_NAME = 100;
  private static final int MAX_LIMIT = 99;
  private final Consumer<Request> handler;

  record Request(Guild guild, Member actor, String channelId, String action, String name, int limit, String targetId,
                 Consumer<String> reply, BooleanSupplier valid) {

    Request(Guild guild, Member actor, String channelId, String action, String name, int limit, String targetId, Consumer<String> reply) {
      this(guild, actor, channelId, action, name, limit, targetId, reply, () -> true);
    }
  }

  DiscordRoomCommands(Consumer<Request> handler) {
    this.handler = handler;
  }

  static void register(Guild guild, List<Command> commands, boolean enabled) {
    var existing = commands.stream().filter(command -> command.getType() == Command.Type.SLASH
        && COMMAND.equals(command.getName())).findFirst();
    if (!enabled) {
      existing.ifPresent(command -> await(guild.deleteCommandById(command.getId())));
      return;
    }
    var desired = Commands.slash(COMMAND, "Управление своей голосовой комнатой").setContexts(InteractionContextType.GUILD).addSubcommands(
        new SubcommandData("name", "Переименовать комнату").addOption(OptionType.STRING, "value", "Новое название до 100 символов", true),
        new SubcommandData("limit", "Изменить лимит участников")
            .addOptions(new OptionData(OptionType.INTEGER, "value", "От 1 до 99 участников, 0 снимает лимит", true).setRequiredRange(0, MAX_LIMIT)),
        new SubcommandData("lock", "Закрыть вход в комнату"),
        new SubcommandData("unlock", "Открыть вход в комнату"),
        new SubcommandData("kick", "Отключить участника от комнаты").addOption(OptionType.USER, "user", "Участник вашей комнаты", true));
    if (existing.isEmpty() || !desired.toData().toMap().equals(SlashCommandData.fromCommand(existing.get()).toData().toMap())) {
      await(guild.upsertCommand(desired));
    }
  }

  @Override
  public void onSlashCommandInteraction(@NotNull SlashCommandInteractionEvent event) {
    var guild = event.getGuild();
    var actor = event.getMember();
    if (!COMMAND.equals(event.getName()) || guild == null || actor == null) {
      return;
    }
    var state = actor.getVoiceState();
    var channel = state == null ? null : state.getChannel();
    if (channel == null) {
      event.reply("Сначала войдите в свою голосовую комнату.").setEphemeral(true).queue();
      return;
    }
    // Bind the request to the original room even if the actor moves while Discord acknowledges it.
    String channelId = channel.getId();
    event.deferReply(true).queue(hook -> {
      Consumer<String> reply = message -> hook.editOriginal(message).queue();
      try {
        this.dispatch(event, guild, actor, channelId, reply);
      } catch (RuntimeException error) {
        reply.accept(RETRY);
      }
    });
  }

  static boolean validName(String raw) {
    String name = raw.strip();
    return !name.codePoints().allMatch(Character::isSpaceChar) && name.length() <= MAX_NAME && !UNSAFE_NAME.matcher(raw).find();
  }

  private void dispatch(SlashCommandInteractionEvent event, Guild guild, Member actor, String channelId, Consumer<String> reply) {
    String action = event.getSubcommandName();
    String name = "";
    int limit = 0;
    String target = "";
    if ("name".equals(action)) {
      var option = event.getOption("value");
      String raw = option == null ? "" : option.getAsString();
      name = raw.strip();
      if (!validName(raw)) {
        reply.accept("Введите название от 1 до 100 символов без упоминаний и управляющих символов.");
        return;
      }
    } else if ("limit".equals(action)) {
      var option = event.getOption("value");
      long value = option == null ? -1 : option.getAsLong();
      if (value < 0 || value > MAX_LIMIT) {
        reply.accept("Укажите число от 0 до 99. Ноль снимает лимит.");
        return;
      }
      limit = (int) value;
    } else if ("kick".equals(action)) {
      var option = event.getOption("user");
      if (option == null) {
        reply.accept("Выберите участника своей комнаты.");
        return;
      }
      target = option.getAsUser().getId();
    } else if (!"lock".equals(action) && !"unlock".equals(action)) {
      reply.accept(RETRY);
      return;
    }
    this.handler.accept(new Request(guild, actor, channelId, action, name, limit, target, reply));
  }
}
