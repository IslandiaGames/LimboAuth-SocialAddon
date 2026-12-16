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

import com.velocitypowered.api.proxy.Player;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Function;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.socialaddon.social.AbstractSocial.ButtonItem;
import net.elytrium.limboauth.socialaddon.social.AbstractSocial.ButtonVisibility;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Coordinates provider consent and confirmation on the original, authenticated player connection. */
final class GameLinkService {

  private static final Logger LOGGER = LoggerFactory.getLogger(GameLinkService.class);
  private static final String APPROVE = "link_yes:";
  private static final String DECLINE = "link_no:";
  private static final String EXPIRED = "Запрос недействителен. Откройте новую ссылку через /addsocial в игре.";
  private final SocialLinkCache cache;
  private final String accountUrl;
  private final String command;
  private final SocialManager messages;
  private final Executor executor;
  private final Commit commit;
  private final Function<String, CompletionStage<Boolean>> sendApproval;

  interface Commit {
    void bind(SocialLinkCache.Request request) throws SQLException;
  }

  GameLinkService(final SocialLinkCache cache, final String accountUrl, final String command, final SocialManager messages,
                  final Executor executor, final Commit commit, final Function<String, CompletionStage<Boolean>> sendApproval) {
    this.cache = cache;
    this.accountUrl = accountUrl;
    this.command = command;
    this.messages = messages;
    this.executor = executor;
    this.commit = commit;
    this.sendApproval = sendApproval;
  }

  boolean admitted(final Player player) {
    return this.cache.admitted(player);
  }

  boolean requiresLogin(final Player player) {
    return this.cache.requiresLogin(player);
  }

  Optional<String> issue(final Player player, final DatabaseField provider, final String contact) {
    // Never put an invitation on an arbitrary configured URL.
    final String prefix = switch (provider) {
      case DISCORD_ID -> this.messages.discord().oauthClient().isPresent() ? this.accountUrl + "#discord=" : "";
      case TELEGRAM_ID -> contact.matches("https://t[.]me/[a-zA-Z0-9_]+/?") ? contact + "?start=" : "";
      case VK_ID -> contact.matches("https://vk[.]me/[a-zA-Z0-9_.]+/?") ? contact + "?ref=" : "";
    };
    return prefix.isEmpty() ? Optional.empty() : this.cache.issue(player, provider).map(token -> prefix + token);
  }

  String discord(final String token, final String discordId, final String username, final OptionalLong approvedVersion) {
    if (!discordId.matches("[1-9][0-9]{0,18}") || !username.matches("[a-zA-Z0-9_.]{2,32}")) {
      throw new IllegalArgumentException("Invalid Discord user");
    }
    final var contact = new SocialLinkCache.Contact(DatabaseField.DISCORD_ID, Long.parseLong(discordId), username);
    final var request = this.cache.reserve(token, contact, approvedVersion);
    this.askPlayer(request);
    return request.session().player().getUsername();
  }

  void startBot(final DatabaseField provider, final long id, final String username, final String token) {
    if (provider == DatabaseField.DISCORD_ID || id <= 0) {
      return;
    }
    try {
      final String safeName = username.matches("[A-Za-z0-9_]{1,32}") ? username : "";
      final var request = this.cache.reserve(token, new SocialLinkCache.Contact(provider, id, safeName));
      final var buttons = List.of(List.of(
          new ButtonItem(APPROVE + request.token(), "Подтвердить", ButtonItem.Color.GREEN),
          new ButtonItem(DECLINE + request.token(), "Отклонить", ButtonItem.Color.RED)));
      this.messages.broadcastMessage(provider.name(), id,
          "Привязать этот аккаунт к игроку " + request.session().player().getUsername() + " на Islandia?\n"
              + "Подтверждайте, только если сами начали привязку в игре.", buttons, ButtonVisibility.PREFER_INLINE);
    } catch (IllegalArgumentException rejected) {
      this.messages.broadcastMessage(provider.name(), id, EXPIRED);
    }
  }

  boolean decideBot(final String field, final long id, final String button) {
    final boolean approve = button.startsWith(APPROVE);
    if (!approve && !button.startsWith(DECLINE)) {
      return false;
    }
    try {
      final String token = button.substring(approve ? APPROVE.length() : DECLINE.length());
      final var request = this.cache.decideBot(token, DatabaseField.valueOf(field), id, approve);
      if (!approve) {
        this.messages.broadcastMessage(field, id, "Привязка отменена.");
      } else if (request.session().approvalVersion().isPresent()) {
        this.requestApproval(request);
      } else {
        this.askPlayer(request);
        this.messages.broadcastMessage(field, id, "Завершите привязку в Minecraft.");
      }
    } catch (IllegalArgumentException rejected) {
      this.messages.broadcastMessage(field, id, EXPIRED);
    }
    return true;
  }

  private void requestApproval(final SocialLinkCache.Request request) {
    // Only an existing account channel receives this credential. The new contact sees a status message.
    try {
      this.sendApproval.apply(request.token()).whenComplete((sent, failure) ->
          this.deliveryResult(request, failure == null && Boolean.TRUE.equals(sent)));
    } catch (RuntimeException failure) {
      this.deliveryResult(request, false);
    }
  }

  private void deliveryResult(final SocialLinkCache.Request request, final boolean sent) {
    if (!this.cache.current(request)) {
      return;
    }
    final var contact = request.contact();
    if (!sent) {
      this.cache.cancelApproval(request.token());
      LOGGER.warn("Game link approval delivery failed service={}", contact.field());
    }
    final String destination = contact.field() == DatabaseField.TELEGRAM_ID ? "почту" : "почту или Telegram";
    final String message = sent
        ? "Проверьте привязанную " + destination + ". Подтвердите выбор по ссылке, затем завершите привязку в Minecraft."
        : "Не удалось отправить подтверждение. Через минуту запросите новую ссылку командой /addsocial в игре.";
    this.messages.broadcastMessage(contact.field().name(), contact.id(), message);
  }

  String approveBot(final String token, final long version) {
    final var request = this.cache.approve(token, version);
    this.askPlayer(request);
    return request.session().player().getUsername();
  }

  private void askPlayer(final SocialLinkCache.Request request) {
    final var player = request.session().player();
    if (!this.cache.current(request)) {
      throw new IllegalArgumentException("Stale player connection");
    }
    player.sendMessage(Component.text("Привязать ", NamedTextColor.GRAY)
        .append(Component.text(request.contact().display(), NamedTextColor.WHITE))
        .append(Component.text(" к " + player.getUsername() + "? Подтверждайте только свой аккаунт."))
        .append(Component.newline())
        .append(Component.text("[Подтвердить]", NamedTextColor.GREEN).decorate(TextDecoration.BOLD)
            .clickEvent(ClickEvent.runCommand("/" + this.command + " accept " + request.token())))
        .append(Component.space())
        .append(Component.text("[Отклонить]", NamedTextColor.RED).decorate(TextDecoration.BOLD)
            .clickEvent(ClickEvent.runCommand("/" + this.command + " decline " + request.token()))));
  }

  void decideGame(final Player player, final String token, final boolean approve) {
    try {
      final var request = this.cache.decideGame(token, player, approve);
      if (!approve) {
        player.sendMessage(Component.text("Привязка отменена.", NamedTextColor.YELLOW));
        this.messages.broadcastMessage(request.contact().field().name(), request.contact().id(), "Привязка отменена в игре.");
        return;
      }
      this.executor.execute(() -> this.complete(request));
    } catch (IllegalArgumentException | RejectedExecutionException rejected) {
      player.sendMessage(Component.text(EXPIRED, NamedTextColor.RED));
    }
  }

  private void complete(final SocialLinkCache.Request request) {
    final var player = request.session().player();
    try {
      if (!this.cache.current(request)) {
        if (this.cache.admitted(player)) {
          player.sendMessage(Component.text(EXPIRED, NamedTextColor.RED));
        }
        return;
      }
      this.commit.bind(request);
      player.sendMessage(Component.text("Аккаунт привязан. Управление доступно в меню бота.", NamedTextColor.GREEN));
    } catch (IllegalArgumentException rejected) {
      player.sendMessage(Component.text("Запрос устарел или аккаунт уже привязан. Проверьте настройки на сайте.", NamedTextColor.RED));
    } catch (SQLException | RuntimeException failure) {
      LOGGER.warn("Game account linking failed service={} reason={}", request.contact().field(), failure.getClass().getSimpleName());
      player.sendMessage(Component.text("Не удалось привязать аккаунт. Проверьте настройки на сайте.", NamedTextColor.RED));
    }
  }
}
