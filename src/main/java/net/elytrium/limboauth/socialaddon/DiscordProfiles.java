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
import static net.elytrium.limboauth.socialaddon.DiscordSnapshot.string;

import com.google.gson.JsonObject;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.MessageEmbed;
import net.dv8tion.jda.api.events.guild.member.GuildMemberJoinEvent;
import net.dv8tion.jda.api.events.interaction.command.UserContextInteractionEvent;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.InteractionHook;
import net.dv8tion.jda.api.interactions.commands.Command;
import net.dv8tion.jda.api.interactions.commands.build.Commands;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import org.jetbrains.annotations.NotNull;

final class DiscordProfiles extends ListenerAdapter implements AutoCloseable {

  private static final String NAME = "Профиль Islandia";
  private static final String UNAVAILABLE = "Профиль Islandia недоступен.";
  private static final String RETRY = "Не удалось загрузить профиль. Попробуйте позже.";
  private final Dao<SocialPlayer, String> socials;
  private final BiFunction<String, Object, JsonObject> post;
  private final Runnable joined;
  private final ThreadPoolExecutor requests = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
  private volatile String guildId = "";

  DiscordProfiles(Dao<SocialPlayer, String> socials, BiFunction<String, Object, JsonObject> post, Runnable joined) {
    this.socials = socials;
    this.post = post;
    this.joined = joined;
  }

  void select(String guildId) {
    this.guildId = guildId;
  }

  void register(Guild guild, List<Command> commands) {
    var existing = commands.stream().filter(command -> command.getType() == Command.Type.USER
        && NAME.equals(command.getName())).findFirst();
    if (this.guildId.equals(guild.getId())) {
      if (existing.isEmpty()) {
        await(guild.upsertCommand(Commands.user(NAME)));
      }
    } else if (existing.isPresent()) {
      await(guild.deleteCommandById(existing.get().getId()));
    }
  }

  @Override
  public void onGuildMemberJoin(@NotNull GuildMemberJoinEvent event) {
    if (this.guildId.equals(event.getGuild().getId())) {
      this.joined.run();
    }
  }

  @Override
  public void onUserContextInteraction(@NotNull UserContextInteractionEvent event) {
    var source = event.getGuild();
    if (!NAME.equals(event.getName()) || source == null) {
      return;
    }
    String guild = source.getId();
    if (!this.guildId.equals(guild) || event.getTargetMember() == null || event.getTarget().isBot()) {
      event.reply(UNAVAILABLE).setEphemeral(true).queue();
      return;
    }
    event.deferReply(true).queue(hook -> {
      try {
        this.requests.execute(() -> this.reply(hook, guild, event.getTarget().getIdLong()));
      } catch (RejectedExecutionException full) {
        hook.editOriginal(RETRY).queue();
      }
    });
  }

  private String linkedName(long discordId) throws SQLException {
    var linked = this.socials.queryForEq(SocialPlayer.DISCORD_DB_FIELD, discordId);
    return linked.size() == 1 ? linked.get(0).getLowercaseNickname() : "";
  }

  private void reply(InteractionHook hook, String guild, long discordId) {
    try {
      String name = this.linkedName(discordId);
      if (name.isEmpty() || !this.guildId.equals(guild)) {
        hook.editOriginal(UNAVAILABLE).queue();
        return;
      }
      var response = this.post.apply("discord/profile", Map.of("guildId", guild, "nickname", name));
      if (!name.equalsIgnoreCase(string(response.get("nickname"))) || !this.guildId.equals(guild) || !name.equals(this.linkedName(discordId))) {
        hook.editOriginal(UNAVAILABLE).queue();
        return;
      }
      hook.editOriginalEmbeds(embed(response)).queue();
    } catch (IdentityRequestException failure) {
      hook.editOriginal("http_404".equals(failure.reason()) ? UNAVAILABLE : RETRY).queue();
    } catch (SQLException | RuntimeException failure) {
      hook.editOriginal(RETRY).queue();
    }
  }

  static MessageEmbed embed(JsonObject profile) {
    String image = string(profile.get("image"));
    String url = string(profile.get("url"));
    var embed = new EmbedBuilder().setColor(0x64B5F6).setTitle(string(profile.get("title")), url.isEmpty() ? null : url)
        .setDescription(string(profile.get("details")));
    if (!image.isEmpty()) {
      embed.setThumbnail(image);
    }
    return embed.build();
  }

  @Override
  public void close() {
    this.guildId = "";
    this.requests.shutdownNow();
  }
}
