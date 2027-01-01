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

package net.elytrium.limboauth.socialaddon.listener;

import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.player.PlayerChannelRegisterEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.proxy.Player;
import java.sql.SQLException;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.LongSupplier;
import net.elytrium.limboauth.socialaddon.SocialLinkMenu;
import net.elytrium.limboauth.socialaddon.listener.SocialMenuCache.Lookup;
import net.elytrium.limboauth.socialaddon.listener.SocialMenuCache.Request;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.slf4j.Logger;

/** Shows account links only after authentication and the first real server connection. */
public final class SocialLinkListener {

  private static final String MELLOW_CHANNEL = "mellow:islandia";
  private static final Component MELLOW_INVITATION = Component.empty()
      .append(Component.text("Mellow Client", NamedTextColor.LIGHT_PURPLE, TextDecoration.BOLD))
      .append(Component.text(" — наш клиент для комфортной игры на Islandia", NamedTextColor.GRAY))
      .append(Component.newline())
      .append(Component.text("Скачать ", NamedTextColor.WHITE))
      .append(Component.text("» ", NamedTextColor.DARK_GRAY))
      .append(Component.text("mellow-client.ru", NamedTextColor.AQUA).clickEvent(ClickEvent.openUrl("https://mellow-client.ru/")));

  private final Dao<SocialPlayer, String> players;
  private final SocialLinkMenu menu;
  private final Logger logger;
  private final SocialMenuCache cache;
  private final Executor executor;

  public SocialLinkListener(final Dao<SocialPlayer, String> players, final SocialLinkMenu menu, final Logger logger,
                            final LongSupplier clock, final Executor executor) {
    this.players = players;
    this.menu = menu;
    this.logger = logger;
    this.cache = new SocialMenuCacheImplementation(clock);
    this.executor = executor;
  }

  @Subscribe
  public void onChannelRegister(final PlayerChannelRegisterEvent event) {
    if (event.getChannels().stream().anyMatch(channel -> MELLOW_CHANNEL.equals(channel.getId()))) {
      this.cache.registeredMellow(event.getPlayer());
    }
  }

  @Subscribe
  public void onServerConnected(final ServerPostConnectEvent event) {
    if (event.getPreviousServer() == null && event.getPlayer().isActive()) {
      this.cache.greet(event.getPlayer(), this.menu.hasAnnouncement());
    }
  }

  public void request(final Player player, final String alias) {
    if (!this.menu.ready(player)) {
      player.sendMessage(Component.text("Завершите вход на сервер и повторите команду.", NamedTextColor.YELLOW));
      return;
    }
    if (player.isActive()) {
      this.cache.request(player, Optional.of(alias)).ifPresent(lookup -> {
        if (lookup.cached().isPresent()) {
          this.invite(lookup);
        } else {
          this.schedule(lookup);
        }
      });
    }
  }

  private void schedule(final Lookup lookup) {
    try {
      this.executor.execute(() -> this.invite(lookup));
    } catch (RejectedExecutionException busy) {
      this.cache.reject(lookup).ifPresent(request -> this.send(lookup.player(), request, Optional.empty()));
    }
  }

  public void retryPending() {
    for (final var player : this.cache.waiting()) {
      if (!player.isActive()) {
        this.cache.disconnect(player);
      } else if (this.menu.ready(player) && this.menu.isAnnouncementAvailable()) {
        this.cache.request(player, Optional.empty()).ifPresent(this::invite);
      }
    }
    for (final var player : this.cache.waitingForClient()) {
      if (!player.isActive()) {
        this.cache.disconnect(player);
      } else if (this.menu.ready(player) && this.cache.claimInvitation(player) && player.isActive()) {
        player.sendMessage(MELLOW_INVITATION);
      }
    }
  }

  private void invite(final Lookup lookup) {
    try {
      if (!this.cache.current(lookup)) {
        return;
      }
      final var player = lookup.player();
      if (!player.isActive()) {
        this.cache.disconnect(player);
        return;
      }
      final var result = lookup.cached().or(() -> this.readLinks(player));
      this.cache.take(lookup, result).ifPresent(request -> this.send(player, request, result));
    } finally {
      this.cache.finish(lookup).ifPresent(this::schedule);
    }
  }

  private Optional<Set<DatabaseField>> readLinks(final Player player) {
    try {
      final var social = this.players.queryForId(player.getUsername().toLowerCase(Locale.ROOT));
      final var linked = EnumSet.noneOf(DatabaseField.class);
      if (social != null) {
        for (final var field : DatabaseField.values()) {
          if (field.getIdFor(social) != null) {
            linked.add(field);
          }
        }
      }
      return Optional.of(Set.copyOf(linked));
    } catch (SQLException | RuntimeException error) {
      this.logger.warn("Could not read social links for the account invitation reason={}", error.getClass().getSimpleName());
      return Optional.empty();
    }
  }

  private void send(final Player player, final Request request, final Optional<Set<DatabaseField>> result) {
    if (!player.isActive() || !this.menu.ready(player)) {
      return;
    }
    if (result.isEmpty()) {
      if (request.alias().isPresent()) {
        player.sendMessage(Component.text("Не удалось проверить привязки. Повторите команду позже.", NamedTextColor.RED));
      }
    } else if (request.alias().isPresent()) {
      player.sendMessage(this.menu.usage(player, request.alias().get(), result.get()));
    } else {
      this.menu.announcement(player, result.get()).ifPresent(player::sendMessage);
    }
  }

  public void invalidate(final Player player) {
    this.cache.invalidate(player);
  }

  @Subscribe
  public void onDisconnect(final DisconnectEvent event) {
    this.cache.disconnect(event.getPlayer());
  }

  public void stop() {
    this.cache.close();
  }
}
