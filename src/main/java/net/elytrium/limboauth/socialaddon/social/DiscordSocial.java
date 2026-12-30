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

package net.elytrium.limboauth.socialaddon.social;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.entities.Activity;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.Role;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.UserSnowflake;
import net.dv8tion.jda.api.events.StatusChangeEvent;
import net.dv8tion.jda.api.events.interaction.component.ButtonInteractionEvent;
import net.dv8tion.jda.api.events.message.MessageReceivedEvent;
import net.dv8tion.jda.api.events.session.ShutdownEvent;
import net.dv8tion.jda.api.exceptions.InvalidTokenException;
import net.dv8tion.jda.api.hooks.ListenerAdapter;
import net.dv8tion.jda.api.interactions.components.ActionRow;
import net.dv8tion.jda.api.interactions.components.buttons.Button;
import net.dv8tion.jda.api.interactions.components.buttons.ButtonStyle;
import net.dv8tion.jda.api.requests.CloseCode;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import net.elytrium.limboauth.socialaddon.Settings;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import okhttp3.OkHttpClient;
import org.jetbrains.annotations.NotNull;
import org.slf4j.LoggerFactory;

public class DiscordSocial extends AbstractSocial {

  private final boolean enabled = Settings.IMP.MAIN.DISCORD.ENABLED;
  private final String token = Settings.IMP.MAIN.DISCORD.TOKEN;
  private volatile boolean memberCache = Settings.IMP.MAIN.DISCORD.GUILD_MEMBER_CACHE_ENABLED;
  private final boolean activityEnabled = Settings.IMP.MAIN.DISCORD.ACTIVITY_ENABLED;
  private final Activity.ActivityType activityType = Settings.IMP.MAIN.DISCORD.ACTIVITY_TYPE;
  private final String activityName = Settings.IMP.MAIN.DISCORD.ACTIVITY_NAME;
  private final String activityUrl = Settings.IMP.MAIN.DISCORD.ACTIVITY_URL;
  private final List<String> addedRoles = List.copyOf(Settings.IMP.MAIN.DISCORD.ON_PLAYER_ADDED);
  private final List<String> removedRoles = List.copyOf(Settings.IMP.MAIN.DISCORD.ON_PLAYER_REMOVED);
  private final List<Object> requiredRoles = List.copyOf(Settings.IMP.MAIN.DISCORD.REQUIRED_ROLES);
  private volatile JDA jda;
  private volatile String callback = "";
  private volatile boolean redirectReady;
  private final boolean redirectConfigured = Settings.IMP.MAIN.DISCORD.OAUTH_REDIRECT_READY;
  private List<RoleAction> onPlayerAddedRoleActions;
  private List<RoleAction> onPlayerRemovedRoleActions;

  public DiscordSocial(SocialMessageListener onMessageReceived, SocialButtonListener onButtonClicked) {
    super(onMessageReceived, onButtonClicked);
  }

  public void configureCallback(final String callback) {
    this.callback = callback;
  }

  public Optional<String> oauthClient() {
    final JDA client = this.connectedClient();
    return this.redirectReady && client != null ? Optional.of(client.getSelfUser().getId()) : Optional.empty();
  }

  public JDA connectedClient() {
    JDA client = this.jda;
    return client != null && client.getStatus() == JDA.Status.CONNECTED ? client : null;
  }

  private void disableMemberCache() {
    if (this.memberCache) {
      this.memberCache = false;
      LoggerFactory.getLogger(DiscordSocial.class).warn("Discord member intent unavailable, retrying without member cache to preserve account messaging");
    }
  }

  static ListenerAdapter connectionListener(CountDownLatch ready, Runnable denied) {
    return new ListenerAdapter() {
      @Override
      public void onStatusChange(@NotNull StatusChangeEvent event) {
        // JDA dispatches ReadyEvent before switching its connection status to CONNECTED.
        if (event.getNewStatus() == JDA.Status.CONNECTED) {
          ready.countDown();
        }
      }

      @Override
      public void onShutdown(@NotNull ShutdownEvent event) {
        if (event.getCloseCode() == CloseCode.DISALLOWED_INTENTS) {
          denied.run();
        }
        ready.countDown();
      }
    };
  }

  public void start() throws SocialInitializationException {
    try {
      JDABuilder jdaBuilder;
      if (this.memberCache) {
        jdaBuilder = JDABuilder.create(this.token, GatewayIntent.DIRECT_MESSAGES, GatewayIntent.GUILD_VOICE_STATES, GatewayIntent.GUILD_MEMBERS);
      } else {
        jdaBuilder = JDABuilder.create(this.token, GatewayIntent.DIRECT_MESSAGES, GatewayIntent.GUILD_VOICE_STATES);
      }

      CountDownLatch ready = new CountDownLatch(1);
      ListenerAdapter connection = connectionListener(ready, this::disableMemberCache);
      this.jda = jdaBuilder.addEventListeners(connection)
          .disableCache(CacheFlag.ACTIVITY, CacheFlag.EMOJI, CacheFlag.STICKER, CacheFlag.CLIENT_STATUS, CacheFlag.ONLINE_STATUS)
          .setActivity(this.activityEnabled ? Activity.of(this.activityType, this.activityName, this.activityUrl) : null)
          .setHttpClientBuilder(new OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS)
              .readTimeout(15, TimeUnit.SECONDS).callTimeout(20, TimeUnit.SECONDS))
          .build();
      if (!ready.await(45, TimeUnit.SECONDS)) {
        throw new TimeoutException("Discord initialization timed out");
      }
      if (this.jda.getStatus() != JDA.Status.CONNECTED) {
        throw new TimeoutException("Discord initialization did not complete");
      }
      // Required guild roles are checked on the message path only. Never bypass that policy via OAuth.
      this.redirectReady = !this.callback.isBlank() && this.requiredRoles.isEmpty()
          && DiscordRedirect.ready(this.jda, this.token, this.callback, this.redirectConfigured);
      this.setPublicContact("https://discord.com/users/" + this.jda.getSelfUser().getId());
      this.jda.removeEventListener(connection);
    } catch (InvalidTokenException | InterruptedException | TimeoutException error) {
      if (error instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      throw new SocialInitializationException(error);
    }

    this.jda.addEventListener(new Listener(this.jda, this.requiredRoles, this::proceedMessage, this::proceedButton));
    this.onPlayerAddedRoleActions = this.addedRoles.stream()
        .map(e -> e.split(" "))
        .map(RoleAction::new)
        .collect(Collectors.toList());
    this.onPlayerRemovedRoleActions = this.removedRoles.stream()
        .map(e -> e.split(" "))
        .map(RoleAction::new)
        .collect(Collectors.toList());
  }

  @Override
  public boolean isEnabled() {
    return this.enabled;
  }

  @Override
  public void stop() {
    this.redirectReady = false;
    if (this.jda != null) {
      this.jda.shutdownNow();
    }
  }

  @Override
  public boolean isRunning() {
    return this.jda != null && this.jda.getStatus() != JDA.Status.SHUTDOWN && this.jda.getStatus() != JDA.Status.FAILED_TO_LOGIN;
  }

  @Override
  public boolean isHealthy() {
    return this.jda != null && this.jda.getStatus() == JDA.Status.CONNECTED;
  }

  @Override
  public String getDbField() {
    return SocialPlayer.DISCORD_DB_FIELD;
  }

  @Override
  public void onPlayerAdded(Long id) {
    this.onPlayerAddedRoleActions.forEach(action -> action.doAction(id));
  }

  @Override
  public void onPlayerRemoved(SocialPlayer player) {
    this.onPlayerRemovedRoleActions.forEach(action -> action.doAction(player.getDiscordID()));
  }

  @Override
  public void sendMessage(Long id, String content, List<List<ButtonItem>> buttons, ButtonVisibility visibility) {
    User user = this.jda.retrieveUserById(id).timeout(15, TimeUnit.SECONDS).complete();
    if (user == null) {
      return;
    }

    List<ActionRow> actionRowList = buttons.stream().map(row ->
        ActionRow.of(row.stream().map(e -> {
          ButtonStyle style;

          switch (e.getColor()) {
            case RED:
              style = ButtonStyle.DANGER;
              break;
            case GREEN:
              style = ButtonStyle.SUCCESS;
              break;
            case LINK:
              style = ButtonStyle.LINK;
              break;
            case PRIMARY:
              style = ButtonStyle.PRIMARY;
              break;
            case SECONDARY:
            default:
              style = ButtonStyle.SECONDARY;
              break;
          }

          return Button.of(style, e.getId(), e.getValue());
        }).collect(Collectors.toList()))
    ).collect(Collectors.toList());

    user.openPrivateChannel()
        .submit()
        .thenAccept(privateChannel -> privateChannel
            .sendMessage(content)
            .setComponents(actionRowList)
            .submit()
            .exceptionally(e -> {
              if (Settings.IMP.MAIN.DEBUG) {
                e.printStackTrace(); // printStackTrace is necessary there
              }
              return null;
            }))
        .exceptionally(e -> {
          if (Settings.IMP.MAIN.DEBUG) {
            e.printStackTrace(); // printStackTrace is necessary there
          }
          return null;
        });
  }

  @Override
  public void sendMessage(SocialPlayer player, String content, List<List<ButtonItem>> buttons, ButtonVisibility visibility) {
    this.sendMessage(player.getDiscordID(), content, buttons, visibility);
  }

  @Override
  public boolean canSend(SocialPlayer player) {
    return player.getDiscordID() != null;
  }

  private static class Listener extends ListenerAdapter {

    private final List<Role> requiredRoles;
    private final SocialMessageListener onMessageReceived;
    private final SocialButtonListener onButtonClicked;

    @SuppressFBWarnings("CT_CONSTRUCTOR_THROW")
    Listener(JDA jda, List<Object> roles, SocialMessageListener onMessageReceived, SocialButtonListener onButtonClicked) {
      List<Role> list = new ArrayList<>();
      for (Object requiredRole : roles) {
        Role roleById;
        if (requiredRole instanceof Long) {
          roleById = jda.getRoleById((Long) requiredRole);
        } else if (requiredRole instanceof String) {
          roleById = jda.getRoleById((String) requiredRole);
        } else {
          throw new IllegalArgumentException("Required-roles entry cannot be of class " + requiredRole.getClass().getName());
        }

        if (roleById != null) {
          list.add(roleById);
        }
      }
      this.requiredRoles = list;
      this.onMessageReceived = onMessageReceived;
      this.onButtonClicked = onButtonClicked;
    }

    @Override
    public void onMessageReceived(@NotNull MessageReceivedEvent event) {
      User user = event.getAuthor();
      if (event.isFromGuild() || user.isBot()) {
        return;
      }

      for (Role role : this.requiredRoles) {
        Member member = role.getGuild().retrieveMember(user).complete();
        if (member == null || !member.getRoles().contains(role)) {
          user.openPrivateChannel()
              .submit()
              .thenAccept(privateChannel -> privateChannel.sendMessage(Settings.IMP.MAIN.DISCORD.NO_ROLES_MESSAGE).queue());
          return;
        }
      }

      this.onMessageReceived.accept(SocialPlayer.DISCORD_DB_FIELD, event.getAuthor().getIdLong(), event.getMessage().getContentRaw());
    }

    @Override
    public void onButtonInteraction(@NotNull ButtonInteractionEvent event) {
      if (event.isFromGuild() || event.getUser().isBot()) {
        return;
      }
      event.deferEdit().queue();
      this.onButtonClicked.accept(SocialPlayer.DISCORD_DB_FIELD, event.getUser().getIdLong(), event.getButton().getId());
    }

  }

  private final class RoleAction {
    private final RoleActionType action;
    private final Role role;

    private RoleAction(String[] serializedAction) {
      this(RoleActionType.valueOf(serializedAction[0].toUpperCase(Locale.ROOT)), serializedAction[1]);
    }

    private RoleAction(RoleActionType action, String roleId) {
      this(action, DiscordSocial.this.jda.getRoleById(roleId));
    }

    private RoleAction(RoleActionType action, Role role) {
      this.action = action;
      this.role = role;
    }

    public void doAction(Long id) {
      this.action.doAction(this.role, id);
    }
  }

  private enum RoleActionType {
    ADDROLE((role, id) -> role.getGuild().addRoleToMember(UserSnowflake.fromId(id), role).queue()),
    REMROLE((role, id) -> role.getGuild().removeRoleFromMember(UserSnowflake.fromId(id), role).queue());

    private final BiConsumer<Role, Long> doAction;

    RoleActionType(BiConsumer<Role, Long> doAction) {
      this.doAction = doAction;
    }

    public void doAction(Role role, long userId) {
      this.doAction.accept(role, userId);
    }
  }
}
