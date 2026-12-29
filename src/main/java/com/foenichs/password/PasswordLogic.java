package com.foenichs.password;

import com.destroystokyo.paper.event.player.PlayerConnectionCloseEvent;
import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.ban.BanListType;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.connection.PlayerLoginConnection;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.event.connection.PlayerConnectionValidateLoginEvent;
import io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.object.ObjectContents;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@SuppressWarnings("UnstableApiUsage")
public final class PasswordLogic implements Listener {

    private final JavaPlugin plugin;
    private final Map<UUID, CompletableFuture<Boolean>> awaiting = new ConcurrentHashMap<>();
    private final Set<UUID> pendingWhitelist = ConcurrentHashMap.newKeySet();
    private static final Key CLICK_KEY = Key.key("password:check");
    private String serverPassword;
    private boolean operatorBypass;
    private boolean whitelistBypass;
    private boolean autoWhitelist;
    private boolean whitelistBypassExpirationEnabled;
    private int whitelistBypassExpirationDays;

    public PasswordLogic(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public void onEnable() {
        plugin.saveDefaultConfig();
        serverPassword = plugin.getConfig().getString("password", "");
        operatorBypass = plugin.getConfig().getBoolean("operator_bypass", true);
        whitelistBypass = plugin.getConfig().getBoolean("whitelist_bypass", true);
        autoWhitelist = plugin.getConfig().getBoolean("auto_whitelist", false);
        whitelistBypassExpirationEnabled = plugin.getConfig().getBoolean("whitelist_bypass_expiration.enabled", false);
        whitelistBypassExpirationDays = plugin.getConfig().getInt("whitelist_bypass_expiration.days", 14);
    }

    public void onDisable() {
        awaiting.clear();
        pendingWhitelist.clear();
    }

    @EventHandler
    public void onValidateLogin(PlayerConnectionValidateLoginEvent event) {
        if (!autoWhitelist || event.isAllowed() || !Bukkit.hasWhitelist()) return;
        if (!(event.getConnection() instanceof PlayerLoginConnection login)) return;

        PlayerProfile profile = login.getAuthenticatedProfile();
        assert profile != null;
        UUID uuid = profile.getId();
        if (uuid == null || Bukkit.getOfflinePlayer(uuid).isWhitelisted()) return;

        if (Bukkit.getBanList(BanListType.PROFILE).isBanned(profile)) return;
        InetSocketAddress address = login.getClientAddress();
        if (Bukkit.getBanList(BanListType.IP).isBanned(address.getAddress())) return;

        event.allow();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerConfigure(AsyncPlayerConnectionConfigureEvent event) {
        try {
            checkPassword(event.getConnection());
        } catch (Throwable t) {
            // The server only logs this and would let the player in
            event.getConnection().disconnect(Component.text("Server requires correct password."));
            throw t;
        }
    }

    private void checkPassword(PlayerConfigurationConnection connection) {
        UUID uuid = connection.getProfile().getId();
        if (uuid == null) return;

        Player player = Bukkit.getPlayer(uuid);
        if (player != null && player.hasPermission("password.bypass")) {
            return;
        }

        OfflinePlayer offline = Bukkit.getOfflinePlayer(uuid);
        boolean whitelistBypassValid = whitelistBypass && offline.isWhitelisted();

        if (whitelistBypassValid && whitelistBypassExpirationEnabled) {
            long lastSeen = offline.getLastSeen();

            if (lastSeen > 0) {
                long expirationMillis = TimeUnit.DAYS.toMillis(whitelistBypassExpirationDays);
                whitelistBypassValid =
                        (System.currentTimeMillis() - lastSeen) < expirationMillis;
            }
        }

        if (whitelistBypassValid) {
            return;
        }
        if (operatorBypass && offline.isOp()) {
            return;
        }

        Dialog dialog = Dialog.create(builder -> builder.empty()
                .base(
                        DialogBase.builder(
                                        Component.empty()
                                                .append(Component.object(
                                                        ObjectContents.sprite(Key.key("items"), Key.key("item/trial_key"))
                                                ))
                                                .append(Component.text(" Password", NamedTextColor.WHITE))
                                )
                                .canCloseWithEscape(false)
                                .body(List.of(
                                        DialogBody.plainMessage(Component.text("This server requires you to enter a password before joining."))
                                ))
                                .inputs(List.of(
                                        DialogInput.text("pw", Component.text("Enter Password", NamedTextColor.GRAY))
                                                .maxLength(128)
                                                .width(200)
                                                .build()
                                ))
                                .build()
                )
                .type(
                        DialogType.multiAction(List.of(
                                ActionButton.create
                                        (Component.text("Submit"),
                                                null,
                                                80,
                                                DialogAction.customClick(CLICK_KEY, null)),
                                ActionButton.create
                                        (Component.text("Cancel"),
                                                null,
                                                80,
                                                DialogAction.customClick(Key.key("password:cancel"), null))
                        )).build()
                )
        );

        CompletableFuture<Boolean> future = new CompletableFuture<>();
        future.completeOnTimeout(false, 1, TimeUnit.MINUTES);

        awaiting.put(uuid, future);

        Audience audience = connection.getAudience();
        audience.showDialog(dialog);

        if (!future.join()) {
            audience.closeDialog();
            connection.disconnect(Component.text("Server requires correct password."));
        }

        awaiting.remove(uuid);
    }

    @EventHandler
    public void onClick(PlayerCustomClickEvent event) {
        if (!(event.getCommonConnection() instanceof PlayerConfigurationConnection cfg)) return;

        UUID uuid = cfg.getProfile().getId();
        if (uuid == null) return;

        Key id = event.getIdentifier();

        if (id.equals(Key.key("password:cancel"))) {
            cfg.disconnect(Component.text("Server requires correct password."));
            CompletableFuture<Boolean> fCancel = awaiting.get(uuid);
            if (fCancel != null) fCancel.complete(false);
            return;
        }

        if (!id.equals(CLICK_KEY)) return;

        DialogResponseView view = event.getDialogResponseView();
        if (view == null) return;

        String entered = view.getText("pw");
        if (entered == null) entered = "";

        boolean correct = !serverPassword.isBlank() && serverPassword.equals(entered);

        if (correct && autoWhitelist) {
            pendingWhitelist.add(uuid);
        }

        CompletableFuture<Boolean> f = awaiting.get(uuid);
        if (f != null) f.complete(correct);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!pendingWhitelist.remove(player.getUniqueId())) return;

        Bukkit.getGlobalRegionScheduler().run(plugin, task -> {
            if (!player.isWhitelisted()) {
                player.setWhitelisted(true);
            }
        });
    }

    @EventHandler
    public void onConnectionClose(PlayerConnectionCloseEvent event) {
        awaiting.remove(event.getPlayerUniqueId());
    }
}