package com.loohp.imageframe.fabric.permissions;

import net.fabricmc.fabric.api.permission.v1.PermissionContextOwner;
import net.fabricmc.fabric.api.permission.v1.PermissionPredicates;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

public class FabricPermissionManager {

    private static final Logger LOGGER = LoggerFactory.getLogger("imageframe-permissions");
    private static final AtomicBoolean PERMISSION_PROVIDER_WARNED = new AtomicBoolean(false);

    public static final String PREFIX = "imageframe.";

    // Command permissions
    public static final String CREATE = "imageframe.create";
    public static final String CREATE_OTHERS = "imageframe.create.others";
    public static final String OVERLAY = "imageframe.overlay";
    public static final String CLONE = "imageframe.clone";
    public static final String PLAYBACK = "imageframe.playback";
    public static final String SELECT = "imageframe.select";
    public static final String GET = "imageframe.get";
    public static final String GET_OTHERS = "imageframe.get.others";
    public static final String LIST = "imageframe.list";
    public static final String INFO = "imageframe.info";
    public static final String REFRESH = "imageframe.refresh";
    public static final String REFRESH_OTHERS = "imageframe.refresh.others";
    public static final String RENAME = "imageframe.rename";
    public static final String RENAME_OTHERS = "imageframe.rename.others";
    public static final String DELETE = "imageframe.delete";
    public static final String DELETE_OTHERS = "imageframe.delete.others";
    public static final String RELOAD = "imageframe.reload";
    public static final String ADMIN = "imageframe.admin";

    public static Identifier toIdentifier(String permission) {
        if (permission.startsWith(PREFIX)) {
            return Identifier.fromNamespaceAndPath("imageframe", permission.substring(PREFIX.length()));
        }
        if (permission.contains(":")) {
            return Identifier.parse(permission);
        }
        return Identifier.fromNamespaceAndPath("imageframe", permission);
    }

    private static boolean checkVanillaOpLevel(PermissionSet permissions, int defaultOpLevel) {
        return switch (defaultOpLevel) {
            case 0 -> true;
            case 1 -> permissions.hasPermission(Permissions.COMMANDS_MODERATOR);
            case 2 -> permissions.hasPermission(Permissions.COMMANDS_GAMEMASTER);
            case 3 -> permissions.hasPermission(Permissions.COMMANDS_ADMIN);
            default -> defaultOpLevel < 0 || permissions.hasPermission(Permissions.COMMANDS_OWNER);
        };
    }

    /**
     * Returns a Brigadier requirement predicate compatible with MC 26.4's CommandBox
     * as well as MC 26.1.2-26.3.
     */
    @SuppressWarnings("unchecked")
    public static Predicate<CommandSourceStack> require(String permission, int defaultOpLevel) {
        Identifier id = toIdentifier(permission);
        PermissionLevel level = PermissionLevel.byId(Math.max(0, Math.min(defaultOpLevel, 4)));
        return (Predicate<CommandSourceStack>) (Predicate<?>) PermissionPredicates.require(id, level);
    }

    /**
     * Check permission on CommandSourceStack with a fallback vanilla OP level.
     * Compatible with LuckPerms and fabric-permission-api-v1.
     *
     * If the installed permission provider throws (e.g. a broken/outdated
     * permission mod), we log it once and fall back to the vanilla OP level
     * instead of letting the exception break command/event handling.
     */
    public static boolean hasPermission(CommandSourceStack source, String permission, int defaultOpLevel) {
        Identifier id = toIdentifier(permission);
        PermissionLevel level = PermissionLevel.byId(Math.max(0, Math.min(defaultOpLevel, 4)));
        if (source instanceof PermissionContextOwner owner) {
            try {
                return owner.checkPermission(id, level);
            } catch (Throwable t) {
                warnProviderFailure(permission, t);
            }
        }
        return checkVanillaOpLevel(source.permissions(), defaultOpLevel);
    }

    /**
     * Check permission on ServerPlayer directly with fallback OP level.
     */
    public static boolean hasPermission(ServerPlayer player, String permission, int defaultOpLevel) {
        Identifier id = toIdentifier(permission);
        PermissionLevel level = PermissionLevel.byId(Math.max(0, Math.min(defaultOpLevel, 4)));
        if (player instanceof PermissionContextOwner owner) {
            try {
                return owner.checkPermission(id, level);
            } catch (Throwable t) {
                warnProviderFailure(permission, t);
            }
        }
        return checkVanillaOpLevel(player.permissions(), defaultOpLevel);
    }

    private static void warnProviderFailure(String permission, Throwable t) {
        if (PERMISSION_PROVIDER_WARNED.compareAndSet(false, true)) {
            LOGGER.warn("[ImageFrame] A permission provider failed while checking '{}'. Falling back to vanilla OP levels. "
                    + "Update your permission mod (e.g. VanillaPermissions 0.2.5+) if this persists.", permission, t);
        }
    }

    /**
     * Check if player has admin bypass or imageframe.admin
     */
    public static boolean isAdmin(CommandSourceStack source) {
        return hasPermission(source, ADMIN, 2);
    }

    public static boolean isAdmin(ServerPlayer player) {
        return hasPermission(player, ADMIN, 2);
    }
}
