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

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.velocitypowered.api.event.PostOrder;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.command.CommandExecuteEvent;
import com.velocitypowered.api.plugin.PluginContainer;
import com.velocitypowered.api.proxy.Player;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.elytrium.limboapi.api.LimboFactory;
import net.elytrium.limboauth.LimboAuth;
import net.elytrium.limboauth.event.ChangePasswordEvent;
import net.elytrium.limboauth.event.PreAuthorizationEvent;
import net.elytrium.limboauth.handler.AuthSessionHandler;
import net.elytrium.limboauth.model.RegisteredPlayer;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer;
import net.elytrium.limboauth.socialaddon.model.SocialPlayer.DatabaseField;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.dao.Dao;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.field.SqlType;
import net.elytrium.limboauth.thirdparty.com.j256.ormlite.stmt.SelectArg;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GameIdentity implements AutoCloseable {

  private static final Gson JSON = new Gson();
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(12);
  // Must expire strictly before the identity service's two-minute security-operation lease.
  private static final long LINK_BUDGET_NANOS = Duration.ofSeconds(30).toNanos();
  // A full guild refresh can require several batches of privilege and leaderboard reads.
  private static final Duration DISCORD_SYNC_TIMEOUT = Duration.ofMinutes(1);
  private static final Logger LOGGER = LoggerFactory.getLogger(GameIdentity.class);
  private final Addon addon;
  private final LimboAuth auth;
  private final Dao<SocialPlayer, String> socials;
  private final String key;
  private final URI service;
  private final String accountUrl;
  private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
  private final ScheduledExecutorService worker = Executors.newScheduledThreadPool(4);
  private final ThreadPoolExecutor requests = new ThreadPoolExecutor(2, 6, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(24));
  private final GameAdmission admission;
  private final SocialLinkCache linkCache = new SocialLinkCacheImplementation(Clock.systemUTC());
  private final SocialLinkRepository linkRepository;
  private final GameLinkService gameLinks;
  private final StaffGroupSync groups;
  private final DiscordGuildSync discord;
  private final StaffGroupSyncLog groupLog = new StaffGroupSyncLog(LOGGER, Clock.systemUTC());
  private final HttpServer server;

  GameIdentity(Addon addon, LimboAuth auth, Dao<SocialPlayer, String> socials, LimboFactory limbo, String key,
               URI service, String accountUrl, InetSocketAddress address) throws IOException {
    this(addon, auth, socials, limbo, key, service, accountUrl, address, new StaffGroupSync());
  }

  GameIdentity(Addon addon, LimboAuth auth, Dao<SocialPlayer, String> socials, LimboFactory limbo, String key,
               URI service, String accountUrl, InetSocketAddress address, StaffGroupSync groups) throws IOException {
    this.addon = addon;
    this.auth = auth;
    this.socials = socials;
    this.key = key;
    this.service = service;
    this.accountUrl = accountUrl;
    this.groups = groups;
    this.admission = new GameAdmission(this, auth, limbo, this.worker);
    this.server = HttpServer.create(address, 16);
    var manager = addon.getSocialManager();
    this.linkRepository = new SocialLinkRepository(socials);
    final String command = Settings.IMP.MAIN == null ? new Settings.MAIN().LINKAGE_MAIN_CMD : Settings.IMP.MAIN.LINKAGE_MAIN_CMD;
    this.gameLinks = new GameLinkService(this.linkCache, accountUrl, command, manager, this.requests, this::bindGame, this::sendApproval);
    if (manager != null && manager.discord().isEnabled()) {
      manager.discord().configureCallback(URI.create(accountUrl).resolve("/api/identity/discord-callback").toString());
    }
    this.discord = manager != null && manager.discord().isEnabled()
        ? new DiscordGuildSync(manager.discord()::connectedClient, socials, this::post, addon.discordStateFile()) : null;
    this.server.setExecutor(this.requests);
    this.server.createContext("/v1/", this::handle);
    this.server.start();
    this.worker.scheduleWithFixedDelay(this::syncGroups, 5, 30, TimeUnit.SECONDS);
    if (this.discord != null) {
      this.discord.start();
    }
  }

  static boolean enabled() {
    return Boolean.parseBoolean(System.getenv("ISLANDIA_IDENTITY_ENABLED"));
  }

  public static GameIdentity open(Addon addon, LimboAuth auth, Dao<SocialPlayer, String> socials) {
    if (!enabled()) {
      return null;
    }
    String key = System.getenv("ISLANDIA_IDENTITY_KEY");
    if (key == null || key.length() < 32) {
      throw new IllegalStateException("Missing identity service key");
    }
    try {
      var limbo = (LimboFactory) addon.getServer().getPluginManager().getPlugin("limboapi").flatMap(PluginContainer::getInstance).orElseThrow();
      return new GameIdentity(addon, auth, socials, limbo, key,
          URI.create(System.getenv().getOrDefault("ISLANDIA_IDENTITY_SERVICE", "http://islandia-staff:8080")),
          System.getenv().getOrDefault("ISLANDIA_PUBLIC_ORIGIN", "https://islandia.su") + "/account/",
          new InetSocketAddress(Integer.parseInt(System.getenv().getOrDefault("ISLANDIA_IDENTITY_PORT", "18187"))));
    } catch (IOException failure) {
      throw new IllegalStateException("Cannot start identity service", failure);
    }
  }

  GameAdmission admission() {
    return this.admission;
  }

  SocialLinkCache linkCache() {
    return this.linkCache;
  }

  GameLinkService gameLinks() {
    return this.gameLinks;
  }

  public void decideLink(final Player player, final String token, final boolean approve) {
    this.gameLinks.decideGame(player, token, approve);
  }

  public void resetAutoLogin(final Player player) {
    if (!this.linkCache.beginReauth(player)) {
      return;
    }
    final String ip = player.getRemoteAddress().getAddress().getHostAddress();
    try {
      this.requests.execute(() -> this.resetAutoLogin(player, ip));
    } catch (RejectedExecutionException busy) {
      this.retryReauth(player, busy);
    }
  }

  private void resetAutoLogin(final Player player, final String ip) {
    if (!this.linkCache.requiresLogin(player)) {
      return;
    }
    try {
      // Clearing only the local password cache would still skip the second factor on a trusted game IP.
      this.post("link-reauth", Map.of("id", player.getUniqueId(), "ip", ip));
      if (!this.linkCache.requiresLogin(player)) {
        return;
      }
      this.auth.removePlayerFromCache(player.getUsername());
      player.sendMessage(Component.text("Автовход сброшен. Перезайдите на сервер с паролем и введите /addsocial.", NamedTextColor.YELLOW));
    } catch (RuntimeException failure) {
      this.retryReauth(player, failure);
    }
  }

  private void retryReauth(final Player player, final RuntimeException failure) {
    LOGGER.warn("Game link reauthentication failed reason={}", failure.getClass().getSimpleName());
    if (this.linkCache.requiresLogin(player)) {
      this.linkCache.retryReauth(player);
      player.sendMessage(Component.text("Не удалось сбросить автовход. Попробуйте ещё раз.", NamedTextColor.RED));
    }
  }

  int port() {
    return this.server.getAddress().getPort();
  }

  public String accountUrl() {
    return this.accountUrl;
  }

  private void handle(HttpExchange exchange) throws IOException {
    try (exchange) {
      String bearer = String.valueOf(exchange.getRequestHeaders().getFirst("Authorization"));
      if (!"POST".equals(exchange.getRequestMethod()) || !MessageDigest.isEqual(bearer.getBytes(StandardCharsets.UTF_8),
          ("Bearer " + this.key).getBytes(StandardCharsets.UTF_8))) {
        exchange.sendResponseHeaders(403, -1);
        return;
      }
      byte[] data = exchange.getRequestBody().readNBytes(8193);
      if (data.length > 8192) {
        exchange.sendResponseHeaders(413, -1);
        return;
      }
      try {
        JsonObject body = JSON.fromJson(new String(data, StandardCharsets.UTF_8), JsonObject.class);
        Object result = this.execute(exchange.getRequestURI().getPath(), body);
        byte[] bytes = JSON.toJson(result).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
      } catch (IllegalArgumentException failure) {
        exchange.sendResponseHeaders(422, -1);
      } catch (Exception failure) {
        LOGGER.warn("Identity bridge operation failed: {}", failure.getClass().getSimpleName());
        exchange.sendResponseHeaders(503, -1);
      }
    }
  }

  private Object execute(String path, JsonObject body) throws SQLException {
    if ("/v1/channel-approval-preview".equals(path)) {
      final var request = this.linkCache.previewApproval(DiscordSnapshot.string(body.get("token")));
      final var session = request.session();
      return Map.of("gameId", session.id(), "nickname", session.player().getUsername(), "service", request.contact().field().name(),
          "username", request.contact().account(), "approvalVersion", session.approvalVersion().orElseThrow());
    }
    if ("/v1/channel-approve".equals(path)) {
      final String token = DiscordSnapshot.string(body.get("token"));
      return Map.of("nickname", this.gameLinks.approveBot(token, version(body, "approvalVersion")));
    }
    if ("/v1/discord/link-preview".equals(path)) {
      final var session = this.linkCache.previewDiscord(DiscordSnapshot.string(body.get("token")));
      final String nickname = session.player().getUsername();
      final String clientId = this.addon.getSocialManager().discord().oauthClient().orElseThrow(IllegalArgumentException::new);
      if (session.approvalVersion().isPresent()) {
        return Map.of("nickname", nickname, "clientId", clientId, "gameId", session.id(), "approvalVersion", session.approvalVersion().getAsLong());
      }
      return Map.of("nickname", nickname, "clientId", clientId);
    }
    if ("/v1/discord/link".equals(path)) {
      final String token = DiscordSnapshot.string(body.get("token"));
      final String id = DiscordSnapshot.id(body.get("discordId"));
      final String username = DiscordSnapshot.string(body.get("username"));
      final var approved = body.has("approvalVersion") ? OptionalLong.of(version(body, "approvalVersion")) : OptionalLong.empty();
      return Map.of("nickname", this.gameLinks.discord(token, id, username, approved));
    }
    if ("/v1/discord/roles".equals(path) || "/v1/discord/voice-channels".equals(path) || "/v1/discord/panel-channels".equals(path)) {
      if (this.discord == null) {
        throw new IllegalStateException("Discord is disabled");
      }
      String guildId = DiscordSnapshot.id(body.get("guildId"));
      if ("/v1/discord/panel-channels".equals(path)) {
        return this.discord.panelChannels(guildId);
      }
      return "/v1/discord/roles".equals(path) ? this.discord.roles(guildId) : this.discord.voiceChannels(guildId);
    }
    if ("/v1/discord/refresh".equals(path)) {
      this.refreshDiscord();
      return true;
    }
    if ("/v1/groups/sync".equals(path)) {
      var recipients = body.getAsJsonArray("recipients");
      if (recipients == null || recipients.size() == 0 || recipients.size() > 100) {
        throw new IllegalArgumentException("Invalid synchronization recipients");
      }
      var ids = new HashSet<UUID>();
      for (var recipient : recipients) {
        if (!recipient.isJsonPrimitive() || !recipient.getAsJsonPrimitive().isString()) {
          throw new IllegalArgumentException("Invalid synchronization recipient");
        }
        UUID id = UUID.fromString(recipient.getAsString());
        if (!id.toString().equalsIgnoreCase(recipient.getAsString()) || !ids.add(id)) {
          throw new IllegalArgumentException("Duplicate synchronization recipient");
        }
      }
      this.synchronizeGroups(Set.copyOf(ids), true);
      return true;
    }
    if ("/v1/group".equals(path)) {
      return this.groups.exists(body.get("name").getAsString());
    }
    String nick = body.get("nickname").getAsString().toLowerCase(Locale.ROOT);
    if (!nick.matches("[a-z0-9_]{1,16}")) {
      throw new IllegalArgumentException();
    }
    var player = this.auth.getPlayerDao().queryForId(nick);
    if (player == null || player.getUuid() == null || player.getUuid().isBlank()) {
      if ("/v1/verify".equals(path) || "/v1/account".equals(path)) {
        if ("/v1/verify".equals(path)) {
          LOGGER.info("Identity credential verification rejected nickname={} reason={}", nick, player == null ? "account_not_found" : "uuid_missing");
        }
        return null;
      }
      throw new IllegalArgumentException();
    }
    var social = this.socials.queryForId(nick);
    if ("/v1/account".equals(path) || "/v1/verify".equals(path)) {
      if ("/v1/verify".equals(path)) {
        String pass = body.get("password").getAsString();
        String totp = player.getTotpToken();
        String reason = null;
        if (pass.isEmpty() || pass.length() > 128) {
          reason = "invalid_password_length";
        } else if (player.getHash() == null || player.getHash().isEmpty()) {
          reason = "password_not_set";
        } else if (social != null && social.isBlocked()) {
          reason = "social_blocked";
        } else if (!AuthSessionHandler.checkPassword(pass, player, this.auth.getPlayerDao())) {
          reason = "password_mismatch";
        } else if (totp != null && !totp.isEmpty()) {
          // Islandia disables native TOTP. Never bypass an unexpected existing credential.
          reason = "unexpected_native_totp";
        }
        if (reason != null) {
          LOGGER.info("Identity credential verification rejected nickname={} game={} reason={}", nick, player.getUuid(), reason);
          return null;
        }
        LOGGER.info("Identity credential verification passed nickname={} game={}", nick, player.getUuid());
      }
      return Map.of("id", player.getUuid(), "nickname", player.getNickname(), "socialProtection", social != null && social.isTotpEnabled(),
          "hasSocial", hasSocial(social));
    }
    if (!player.getUuid().equalsIgnoreCase(body.get("id").getAsString())) {
      throw new IllegalArgumentException();
    }
    switch (path) {
      case "/v1/discord/link-telegram", "/v1/channel-approval-telegram" -> {
        final String token = DiscordSnapshot.string(body.get("token"));
        final SocialLinkCache.Session session;
        if ("/v1/channel-approval-telegram".equals(path)) {
          final var request = this.linkCache.previewApproval(token);
          if (request.contact().field() != DatabaseField.VK_ID) {
            throw new IllegalArgumentException("Telegram cannot confirm its own binding");
          }
          session = request.session();
        } else {
          session = this.linkCache.previewDiscord(token);
        }
        if (!session.id().toString().equalsIgnoreCase(player.getUuid()) || session.approvalVersion().isEmpty()) {
          throw new IllegalArgumentException("Unexpected Telegram confirmation");
        }
        return social != null && social.getTelegramID() != null
            && this.addon.getSocialManager().sendTelegram(social.getTelegramID(), DiscordSnapshot.string(body.get("message")));
      }
      case "/v1/notify" -> {
        if (!hasSocial(social)) {
          throw new IllegalArgumentException("No linked social channel");
        }
        if (!this.addon.getSocialManager().canDeliver(social)) {
          throw new IllegalStateException("No available social provider");
        }
        this.addon.getSocialManager().broadcastMessage(social, body.get("message").getAsString());
      }
      case "/v1/validate-password" -> this.validatePassword(body.get("password").getAsString());
      case "/v1/reset" -> {
        this.linkCache.restrict(UUID.fromString(player.getUuid()));
        String password = body.get("password").getAsString();
        this.validatePassword(password);
        var update = this.auth.getPlayerDao().updateBuilder();
        update.updateColumnValue(RegisteredPlayer.HASH_FIELD, RegisteredPlayer.genHash(password));
        update.where().eq(RegisteredPlayer.LOWERCASE_NICKNAME_FIELD, nick).and().eq(RegisteredPlayer.UUID_FIELD, player.getUuid());
        if (update.update() != 1) {
          throw new IllegalArgumentException();
        }
        this.revoke(nick);
        if (body.get("clearSocial").getAsBoolean() && social != null) {
          this.addon.getSocialManager().unregisterHook(social);
          this.socials.delete(social);
          this.addon.socialLinksChanged(nick);
          this.refreshDiscord();
        }
      }
      case "/v1/revoke" -> this.revoke(nick);
      case "/v1/factor" -> {
        this.linkCache.restrict(UUID.fromString(player.getUuid()));
        if (social != null) {
          var update = this.socials.updateBuilder();
          update.updateColumnValue(SocialPlayer.TOTP_ENABLED_FIELD, body.get("enabled").getAsBoolean());
          update.where().eq(SocialPlayer.LOWERCASE_NICKNAME_FIELD, nick);
          update.update();
        }
      }
      case "/v1/channels" -> {
        JsonObject channels = new JsonObject();
        for (var field : SocialPlayer.DatabaseField.values()) {
          JsonObject channel = new JsonObject();
          channel.addProperty("bound", social != null && field.getIdFor(social) != null);
          channel.addProperty("contact", this.addon.getSocialManager().getPublicContact(field.name()).orElse(""));
          if (field == SocialPlayer.DatabaseField.DISCORD_ID && social != null && social.getDiscordID() != null) {
            channel.addProperty("discordId", social.getDiscordID().toString());
          }
          channels.add(field.name(), channel);
        }
        return channels;
      }
      case "/v1/channel-preview" -> {
        final var contact = this.linkCache.web(nick, body.get("token").getAsString(), false);
        return Map.of("service", contact.field().name(), "username", "ID " + contact.id());
      }
      case "/v1/channel" -> {
        this.channel(nick, body, social);
        this.linkCache.restrict(UUID.fromString(player.getUuid()));
        this.refreshDiscord();
      }
      default -> throw new IllegalArgumentException();
    }
    return true;
  }

  private void validatePassword(String password) {
    var config = net.elytrium.limboauth.Settings.IMP.MAIN;
    if (password.length() < config.MIN_PASSWORD_LENGTH || password.getBytes(StandardCharsets.UTF_8).length > config.MAX_PASSWORD_LENGTH
        || password.chars().anyMatch(Character::isWhitespace) || config.CHECK_PASSWORD_STRENGTH && this.auth.getUnsafePasswords().contains(password)) {
      throw new IllegalArgumentException();
    }
  }

  private void channel(String nick, JsonObject body, SocialPlayer social) throws SQLException {
    String raw = body.get("token").getAsString();
    if (!raw.isEmpty()) {
      final var contact = this.linkCache.web(nick, raw, true);
      final var result = this.linkRepository.bind(nick, contact.field(), contact.id(), () -> true);
      this.addon.socialLinksChanged(nick);
      this.linked(nick, contact, result);
    } else {
      var field = SocialPlayer.DatabaseField.valueOf(body.get("field").getAsString());
      if (social == null || field.getIdFor(social) == null) {
        throw new IllegalArgumentException();
      }
      var update = this.socials.updateBuilder();
      update.updateColumnValue(field.name(), new SelectArg(SqlType.LONG, null));
      update.where().eq(SocialPlayer.LOWERCASE_NICKNAME_FIELD, nick).and().eq(field.name(), field.getIdFor(social));
      if (update.update() != 1) {
        throw new IllegalArgumentException();
      }
      this.addon.socialLinksChanged(nick);
      this.addon.getSocialManager().unregisterHook(field.name(), social);
    }
  }

  public void inviteChannel(final String nickname, final String field, final long id) {
    if (nickname.matches("[a-zA-Z0-9_]{1,16}")) {
      final var contact = new SocialLinkCache.Contact(DatabaseField.valueOf(field), id, "");
      final var token = this.linkCache.offerWeb(nickname.toLowerCase(Locale.ROOT), contact);
      if (token.isPresent()) {
        this.addon.getSocialManager().broadcastMessage(field, id,
            "Подтвердите привязку к " + nickname + " в течение 5 минут: " + this.accountUrl + "#social=" + token.get());
        return;
      }
    }
    this.addon.getSocialManager().broadcastMessage(field, id, "Отправьте команду привязки со своим игровым ником.");
  }

  private void bindGame(final SocialLinkCache.Request request) throws SQLException {
    final var session = request.session();
    final String nick = session.player().getUsername().toLowerCase(Locale.ROOT);
    final var account = this.auth.getPlayerDao().queryForId(nick);
    if (account == null || !session.id().toString().equalsIgnoreCase(account.getUuid())) {
      throw new IllegalArgumentException("Account changed");
    }
    final var contact = request.contact();
    if (!this.linkRepository.available(nick, contact.field(), contact.id()) || !this.linkCache.current(request)) {
      throw new IllegalArgumentException("Social binding unavailable");
    }
    final long started = System.nanoTime();
    final var change = new JsonObject();
    change.addProperty("id", session.id().toString());
    change.addProperty("field", contact.field().name());
    session.approvalVersion().ifPresent(version -> change.addProperty("approvalVersion", version));
    final var lease = this.post("channel-changing", change);
    final var value = lease.get("operation");
    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
      throw new IllegalArgumentException("No channel reservation");
    }
    final UUID operation = UUID.fromString(value.getAsString());
    if (!operation.toString().equals(value.getAsString())) {
      throw new IllegalArgumentException("Invalid channel reservation");
    }
    final SocialLinkRepository.Result result;
    try {
      result = this.linkRepository.bind(nick, contact.field(), contact.id(),
          () -> this.linkCache.current(request) && System.nanoTime() - started < LINK_BUDGET_NANOS);
      this.addon.socialLinksChanged(nick);
    } finally {
      this.channelChanged(session.id(), contact.field(), operation);
      // The reservation advances the account version even if the write is cancelled.
      if (session.approvalVersion().isPresent() && lease.has("credentialVersion")) {
        this.linkCache.advanceVersion(session, version(lease, "credentialVersion"));
      }
    }
    this.linked(nick, contact, result);
    this.refreshDiscord();
  }

  private void linked(final String nick, final SocialLinkCache.Contact contact, final SocialLinkRepository.Result result) {
    if (result == SocialLinkRepository.Result.REJECTED) {
      throw new IllegalArgumentException("Social binding conflict");
    }
    if (result == SocialLinkRepository.Result.CREATED) {
      this.addon.afterFirstLink(nick);
    }
    final var manager = this.addon.getSocialManager();
    manager.registerHook(contact.field().name(), contact.id());
    manager.broadcastMessage(contact.field().name(), contact.id(),
        "✅ Аккаунт " + nick + " успешно привязан к Islandia. Управление аккаунтом доступно в меню ниже.", this.addon.getKeyboard());
  }

  private void channelChanged(final UUID id, final DatabaseField provider, final UUID operation) {
    try {
      this.post("channel-changed", Map.of("id", id, "operation", operation));
    } catch (RuntimeException failure) {
      // The operation expires on its own. Never replay the binding on acknowledgement failure.
      LOGGER.warn("Could not notify identity service about linked channel provider={} reason={}", provider, failure.getClass().getSimpleName());
    }
  }

  private void revoke(String nick) {
    this.auth.removePlayerFromCache(nick);
    this.addon.getServer().getPlayer(nick).ifPresent(player -> player.disconnect(Component.text("Войдите в Islandia ещё раз.")));
  }

  private static boolean hasSocial(SocialPlayer social) {
    return social != null && (social.getTelegramID() != null || social.getVkID() != null || social.getDiscordID() != null);
  }

  @Subscribe
  public void loginHelp(PreAuthorizationEvent event) {
    Player player = event.getPlayer();
    player.sendMessage(Component.text("Забыли пароль? Восстановить доступ", NamedTextColor.GREEN)
        .clickEvent(ClickEvent.openUrl(this.accountUrl + "?forgot=1&nickname=" + player.getUsername())));
  }

  JsonObject start(Player player, boolean passwordChecked) {
    String nick = player.getUsername().toLowerCase(Locale.ROOT);
    try {
      var account = this.auth.getPlayerDao().queryForId(nick);
      if (account == null || !player.getUniqueId().toString().equalsIgnoreCase(account.getUuid())) {
        throw new IllegalStateException("Unknown game account");
      }
      var social = this.socials.queryForId(nick);
      if (social != null && social.isBlocked()) {
        JsonObject blocked = new JsonObject();
        blocked.addProperty("state", "blocked");
        return blocked;
      }
      return this.post("start", Map.of("id", player.getUniqueId(), "nickname", player.getUsername(),
          "ip", player.getRemoteAddress().getAddress().getHostAddress(), "protectedAccount", social != null && social.isTotpEnabled(),
          "hasSocial", hasSocial(social), "hasTelegram", social != null && social.getTelegramID() != null, "passwordChecked", passwordChecked));
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot load social protection", failure);
    }
  }

  @Subscribe
  public void passwordChanged(ChangePasswordEvent event) {
    var id = event.getPlayerInfo().getUuid();
    if (id != null && !id.isBlank()) {
      this.linkCache.restrict(UUID.fromString(id));
      this.post("changed", Map.of("id", id));
    }
  }

  @Subscribe(order = PostOrder.FIRST)
  public void command(CommandExecuteEvent event) {
    if (event.getCommandSource() instanceof Player player) {
      String label = event.getCommand().split(" ", 2)[0].toLowerCase(Locale.ROOT);
      if (List.of("changepassword", "changepass", "cp", "forgotpassword", "forgot").contains(label)) {
        event.setResult(CommandExecuteEvent.CommandResult.denied());
        player.sendMessage(Component.text("Пароль игрового аккаунта: " + this.accountUrl + (label.startsWith("forgot") ? "?forgot=1" : "")));
      }
    }
  }

  private static long version(final JsonObject body, final String field) {
    final var value = body.get(field);
    if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()
        || !value.getAsString().matches("0|[1-9][0-9]{0,18}")) {
      throw new IllegalArgumentException("Invalid account version");
    }
    return Long.parseLong(value.getAsString());
  }

  private CompletionStage<Boolean> sendApproval(final String token) {
    // Staff calls back into the bridge to verify the pending account pair. Keep the request workers free.
    final var request = this.request("bot-link-approval", Map.of("token", token));
    return this.client.sendAsync(request, HttpResponse.BodyHandlers.discarding()).thenApply(response -> response.statusCode() / 100 == 2);
  }

  private HttpRequest request(final String action, final Object payload) {
    return HttpRequest.newBuilder(this.service.resolve("/internal/identity/" + action))
        .timeout("discord/sync".equals(action) ? DISCORD_SYNC_TIMEOUT : REQUEST_TIMEOUT)
        .header("Authorization", "Bearer " + this.key).header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(payload))).build();
  }

  JsonObject post(String action, Object payload) {
    final var request = this.request(action, payload);
    try {
      var result = this.client.send(request, HttpResponse.BodyHandlers.ofString());
      if (result.statusCode() == 409 && "poll".equals(action)) {
        JsonObject expired = new JsonObject();
        expired.addProperty("state", "expired");
        return expired;
      }
      if (result.statusCode() / 100 != 2 || ("groups".equals(action) || action.startsWith("discord/")) && result.statusCode() != 200) {
        throw new IdentityRequestException(action, "http_" + result.statusCode());
      }
      if (result.body().isBlank() && !"groups".equals(action)) {
        return new JsonObject();
      }
      JsonObject response;
      try {
        response = JSON.fromJson(result.body(), JsonObject.class);
      } catch (JsonParseException | IllegalStateException failure) {
        throw new IdentityRequestException(action, "invalid_response", failure);
      }
      // Only an explicit JSON object can revoke all managed Staff assignments.
      if (response == null) {
        throw new IdentityRequestException(action, "invalid_response");
      }
      return response;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IdentityRequestException(action, "interrupted", interrupted);
    } catch (IOException failure) {
      throw new IdentityRequestException(action, "io_" + failure.getClass().getSimpleName(), failure);
    }
  }

  private void refreshDiscord() {
    if (this.discord != null) {
      this.discord.refresh();
    }
  }

  private void syncGroups() {
    this.synchronizeGroups(Set.of(), false);
  }

  private synchronized void synchronizeGroups(Set<UUID> recipients, boolean requireSuccess) {
    // Hold the lock while fetching as well: an older periodic snapshot must never
    // overwrite a completed, explicitly requested synchronization.
    String stage = "fetch";
    try {
      JsonObject snapshot = this.post("groups", Map.of());
      stage = "apply";
      this.groups.apply(snapshot, recipients);
      this.groupLog.recovered();
    } catch (RuntimeException failure) {
      this.groupLog.failed(stage, failure);
      if (requireSuccess) {
        throw failure;
      }
    }
  }

  @Override
  public void close() {
    if (this.discord != null) {
      this.discord.close();
    }
    this.linkCache.close();
    this.admission.close();
    this.server.stop(0);
    this.worker.shutdown();
    this.requests.shutdownNow();
  }
}
