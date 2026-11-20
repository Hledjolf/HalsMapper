package halsmapper.hytale;

import com.hypixel.hytale.protocol.GameMode;
import com.hypixel.hytale.server.core.Constants;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.modules.singleplayer.SingleplayerModule;
import com.hypixel.hytale.server.core.permissions.PermissionsModule;
import com.hypixel.hytale.server.core.universe.PlayerRef;

import java.util.UUID;

/**
 * Who may do what (design README §7): operators ({@code halsmapper.op}) everything; Creative-mode players the parts
 * the operator leaves on; Survival players nothing directly. The singleplayer owner counts as an operator, as in
 * CommandDeck.
 */
public final class Permissions {
    public static final String OP = "halsmapper.op";

    private Permissions() {}

    public static boolean isOperator(UUID id) {
        if (id == null) return false;
        if (Constants.SINGLEPLAYER && SingleplayerModule.isOwner(id)) return true;
        PermissionsModule perms = PermissionsModule.get();
        return perms != null && perms.hasPermission(id, OP);
    }

    /** The player's game mode is Creative. Must be called on the player's world thread. */
    public static boolean isCreative(PlayerRef ref) {
        if (ref == null || ref.getReference() == null) return false;
        Player p = ref.getReference().getStore().getComponent(ref.getReference(), Player.getComponentType());
        return p != null && p.getGameMode() == GameMode.Creative;
    }
}
