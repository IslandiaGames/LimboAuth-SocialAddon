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

import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.socialaddon.social.AbstractSocial;
import net.elytrium.limboauth.socialaddon.social.DiscordSocial;
import net.elytrium.limboauth.socialaddon.social.SocialButtonListenerAdapter;
import net.elytrium.limboauth.socialaddon.social.SocialFailureReason;
import net.elytrium.limboauth.socialaddon.social.SocialMessageListenerAdapter;
import net.elytrium.limboauth.socialaddon.social.TelegramSocial;
import net.elytrium.limboauth.socialaddon.social.VKSocial;
import org.slf4j.Logger;

public class SocialManager {

  private final List<SocialRuntime> providers;
  private final DiscordSocial discord = new DiscordSocial(this::onMessageReceived, this::onButtonClicked);
  private final List<SocialMessageListenerAdapter> messageEvents = new CopyOnWriteArrayList<>();
  private final Map<String, SocialButtonListenerAdapter> buttonEvents = new ConcurrentHashMap<>();
  private final Map<String, String> buttonIdMap = new ConcurrentHashMap<>();
  private final SocialStatusWriter status;
  private final Logger logger;
  private volatile boolean stopped;
  private volatile Optional<GameLinkService> links = Optional.empty();

  public SocialManager(Logger logger, Path statusPath) {
    this.logger = logger;
    this.providers = List.of(
        new SocialRuntime("discord", this.discord, logger),
        new SocialRuntime("telegram", new TelegramSocial(this::onMessageReceived, this::onButtonClicked, this::onLink), logger),
        new SocialRuntime("vk", new VKSocial(this::onMessageReceived, this::onButtonClicked, this::onLink), logger));
    this.status = new SocialStatusWriter(statusPath, this.providers, logger, Clock.systemUTC());
  }

  void setGameLinks(final GameLinkService links) {
    this.links = Optional.of(links);
  }

  private boolean onLink(final SocialPlayer.DatabaseField provider, final long sender, final String username, final String token) {
    final var current = this.links;
    if (this.stopped || current.isEmpty()) {
      return false;
    }
    current.get().startBot(provider, sender, username, token);
    return true;
  }

  DiscordSocial discord() {
    return this.discord;
  }

  void onMessageReceived(String dbField, Long id, String message) {
    if (this.stopped) {
      return;
    }
    String buttonId = this.buttonIdMap.get(message);
    if (buttonId != null && this.buttonEvents.containsKey(buttonId)) {
      this.onButtonClicked(dbField, id, buttonId);
      return;
    }

    this.messageEvents.forEach(event -> {
      try {
        event.accept(dbField, id, message);
      } catch (Exception e) {
        this.broadcastMessage(dbField, id, Settings.IMP.MAIN.STRINGS.SOCIAL_EXCEPTION_CAUGHT);
        this.logRequestFailure(dbField, "message", e);
      }
    });
  }

  private void onButtonClicked(String dbField, Long id, String buttonId) {
    if (this.stopped) {
      return;
    }
    if (buttonId == null || this.links.filter(service -> service.decideBot(dbField, id, buttonId)).isPresent()) {
      return;
    }
    SocialButtonListenerAdapter buttonListenerAdapter = this.buttonEvents.get(buttonId);
    if (buttonListenerAdapter != null) {
      try {
        buttonListenerAdapter.accept(dbField, id);
      } catch (Exception e) {
        this.broadcastMessage(dbField, id, Settings.IMP.MAIN.STRINGS.SOCIAL_EXCEPTION_CAUGHT);
        this.logRequestFailure(dbField, "button", e);
      }
    }
  }

  private void logRequestFailure(String dbField, String operation, Exception error) {
    Throwable current = error;
    String sqlState = "none";
    int sqlCode = 0;
    for (int depth = 0; depth < 8; depth++) {
      if (current instanceof SQLException sql) {
        String state = sql.getSQLState();
        sqlState = state != null && state.matches("[A-Z0-9]{5}") ? state : "unknown";
        sqlCode = sql.getErrorCode();
        break;
      }
      if (current.getCause() == null || current.getCause() == current) {
        break;
      }
      current = current.getCause();
    }
    this.logger.warn("Social request failed provider={} operation={} reason={} sql_state={} sql_code={}",
        dbField, operation, SocialFailureReason.describe(error), sqlState, sqlCode);
  }

  public void addMessageEvent(SocialMessageListenerAdapter event) {
    this.messageEvents.add(event);
  }

  public void addButtonEvent(String id, SocialButtonListenerAdapter event) {
    this.buttonEvents.put(id, event);
  }

  public void removeButtonEvent(String id) {
    this.buttonEvents.remove(id);
  }

  public void start() {
    this.providers.forEach(SocialRuntime::start);
    this.status.start();
  }

  public void stop() {
    this.stopped = true;
    this.providers.forEach(SocialRuntime::stop);
    this.status.stop();
  }

  void stopForShutdown() {
    this.stopped = true;
    SocialRuntime.stopForShutdown(this.providers, System::nanoTime);
    this.status.stop();
  }

  public Optional<String> getPublicContact(String dbField) {
    if (this.stopped) {
      return Optional.empty();
    }
    return this.providers.stream().filter(SocialRuntime::isEnabled)
        .map(SocialRuntime::getSocial).filter(social -> social.getDbField().equals(dbField))
        .map(AbstractSocial::getPublicContact).filter(contact -> !contact.isBlank()).findFirst();
  }

  public boolean canDeliver(SocialPlayer player) {
    return this.providers.stream().anyMatch(provider -> provider.isAvailable() && provider.getSocial().canSend(player));
  }

  public void unregisterHook(SocialPlayer player) {
    this.providers.stream()
        .filter(e -> e.getSocial().canSend(player))
        .forEach(e -> e.execute(social -> social.onPlayerRemoved(player)));
  }

  public void unregisterHook(String dbField, SocialPlayer player) {
    this.providers.stream()
        .filter(e -> e.getSocial().canSend(player))
        .filter(e -> e.getSocial().getDbField().equals(dbField))
        .forEach(e -> e.execute(social -> social.onPlayerRemoved(player)));
  }

  public void registerHook(String dbField, Long id) {
    this.providers.stream()
        .filter(e -> e.getSocial().getDbField().equals(dbField))
        .forEach(e -> e.execute(social -> social.onPlayerAdded(id)));
  }

  public void registerKeyboard(List<List<AbstractSocial.ButtonItem>> keyboard) {
    for (List<AbstractSocial.ButtonItem> items : keyboard) {
      for (AbstractSocial.ButtonItem item : items) {
        this.buttonIdMap.put(item.getValue(), item.getId());
      }
    }
  }

  public void registerButton(AbstractSocial.ButtonItem item) {
    this.buttonIdMap.put(item.getValue(), item.getId());
  }

  boolean sendTelegram(long id, String message) {
    return this.providers.stream()
        .filter(provider -> SocialPlayer.TELEGRAM_DB_FIELD.equals(provider.getSocial().getDbField()))
        .anyMatch(provider -> provider.execute(social -> social.sendMessage(id, message)));
  }

  public void broadcastMessage(SocialPlayer player, String message, List<List<AbstractSocial.ButtonItem>> item) {
    this.broadcastMessage(player, message, item, AbstractSocial.ButtonVisibility.DEFAULT);
  }

  public void broadcastMessage(SocialPlayer player, String message,
                               List<List<AbstractSocial.ButtonItem>> item, AbstractSocial.ButtonVisibility visibility) {
    this.providers.stream()
        .filter(e -> e.getSocial().canSend(player))
        .forEach(e -> e.execute(social -> social.sendMessage(player, message, item, visibility)));
  }

  public void broadcastMessage(SocialPlayer player, String message) {
    this.providers.stream()
        .filter(e -> e.getSocial().canSend(player))
        .forEach(e -> e.execute(social -> social.sendMessage(player, message)));
  }

  public void broadcastMessage(String dbField, Long id, String message, List<List<AbstractSocial.ButtonItem>> item) {
    this.broadcastMessage(dbField, id, message, item, AbstractSocial.ButtonVisibility.DEFAULT);
  }


  public void broadcastMessage(String dbField, Long id, String message,
                               List<List<AbstractSocial.ButtonItem>> item, AbstractSocial.ButtonVisibility visibility) {
    this.providers.stream()
        .filter(e -> e.getSocial().getDbField().equals(dbField))
        .forEach(e -> e.execute(social -> social.sendMessage(id, message, item, visibility)));
  }

  public void broadcastMessage(String dbField, Long id, String message) {
    this.providers.stream()
        .filter(e -> e.getSocial().getDbField().equals(dbField))
        .forEach(e -> e.execute(social -> social.sendMessage(id, message)));
  }
}
