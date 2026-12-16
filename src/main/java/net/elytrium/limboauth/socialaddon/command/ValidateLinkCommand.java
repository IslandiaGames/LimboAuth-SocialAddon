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

package net.elytrium.limboauth.socialaddon.command;

import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import net.elytrium.commons.config.Placeholders;
import net.elytrium.limboauth.socialaddon.Addon;
import net.elytrium.limboauth.socialaddon.Settings;
import net.elytrium.limboauth.socialaddon.SocialLinkMenu;

public class ValidateLinkCommand implements SimpleCommand {

  private final Addon addon;
  private final BiConsumer<Player, String> showMenu;

  public ValidateLinkCommand(final Addon addon, final SocialLinkMenu linkMenu) {
    this(addon, (player, alias) -> player.sendMessage(linkMenu.usage(player, alias)));
  }

  public ValidateLinkCommand(final Addon addon, final BiConsumer<Player, String> showMenu) {
    this.addon = addon;
    this.showMenu = showMenu;
  }

  @Override
  public void execute(Invocation invocation) {
    CommandSource source = invocation.source();
    String[] args = invocation.arguments();

    if (source instanceof Player) {
      Player player = (Player) source;

      final var identity = this.addon.identity();
      if (identity != null && args.length == 1 && "reauth".equals(args[0])) {
        identity.resetAutoLogin(player);
        return;
      }
      if (identity != null && args.length == 2 && ("accept".equals(args[0]) || "decline".equals(args[0]))) {
        identity.decideLink(player, args[1], "accept".equals(args[0]));
        return;
      }
      if (args.length == 0 || identity != null) {
        this.showMenu.accept(player, invocation.alias());
      } else {
        try {
          String username = player.getUsername().toLowerCase(Locale.ROOT);
          Integer validCode = this.addon.getCode(username);
          if (validCode != null) {
            if (validCode == Integer.parseInt(args[0])) {
              Addon.TempAccount tempAccount = this.addon.getTempAccount(username);
              this.addon.linkSocial(username, tempAccount.getDbField(), tempAccount.getId());
              this.addon.getSocialManager().registerHook(tempAccount.getDbField(), tempAccount.getId());
              this.addon.getSocialManager()
                  .broadcastMessage(tempAccount.getDbField(), tempAccount.getId(), Settings.IMP.MAIN.STRINGS.LINK_SUCCESS, this.addon.getKeyboard());
              player.sendMessage(Addon.getSerializer().deserialize(Settings.IMP.MAIN.STRINGS.LINK_SUCCESS_GAME));
            } else {
              source.sendMessage(Addon.getSerializer()
                  .deserialize(Placeholders.replace(Settings.IMP.MAIN.STRINGS.LINK_WRONG_CODE, player.getUsername())));
            }

            this.addon.removeCode(username);
          } else {
            this.showMenu.accept(player, invocation.alias());
          }
        } catch (NumberFormatException ignored) {
          this.showMenu.accept(player, invocation.alias());
        } catch (SQLException ex) {
          throw new IllegalStateException(ex);
        }
      }
    }
  }

  @Override
  public List<String> suggest(Invocation invocation) {
    return SimpleCommand.super.suggest(invocation);
  }

  @Override
  public boolean hasPermission(Invocation invocation) {
    return SimpleCommand.super.hasPermission(invocation);
  }
}
