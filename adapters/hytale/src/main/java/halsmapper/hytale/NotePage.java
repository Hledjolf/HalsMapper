package halsmapper.hytale;

import com.hypixel.hytale.component.ComponentAccessor;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.packets.interface_.CustomPageLifetime;
import com.hypixel.hytale.server.core.entity.InteractionContext;
import com.hypixel.hytale.server.core.entity.entities.player.pages.CustomUIPage;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.modules.interaction.interaction.config.server.OpenCustomUIInteraction;
import com.hypixel.hytale.server.core.ui.builder.UICommandBuilder;
import com.hypixel.hytale.server.core.ui.builder.UIEventBuilder;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import org.bson.BsonDocument;
import org.bson.BsonValue;

/**
 * The page a hunt's note opens (design V1.2 §2.3, HM-006 P11): our note item's right-click runs an OpenCustomUI
 * interaction with this page's id; the page reads the held stack's metadata and shows its title and the unlocked
 * text on the game's lore page layout ({@code Pages/BlockLorePage.ui}).
 *
 * <p>Not the game's {@code BlockLorePage}: it sets {@code #PageTitle.Text} from a {@code Message}, which the client
 * accepts only for translation keys. A raw text message there crashes the client ("CustomUI Set command couldn't
 * set value. Selector: #PageTitle.Text -> No parameterless constructor defined for type 'System.String'",
 * playtests 2026-11-11). So the title and body go in as plain strings.
 */
final class NotePage implements OpenCustomUIInteraction.CustomPageSupplier {
    static final String LAYOUT = "Pages/BlockLorePage.ui";

    @Override
    @SuppressWarnings("deprecation") // ItemStack.getMetadata: see Hunts.writeNote.
    public CustomUIPage tryCreate(Ref<EntityStore> ref, ComponentAccessor<EntityStore> acc, PlayerRef player, InteractionContext ctx) {
        ItemStack held = ctx == null ? null : ctx.getHeldItem();
        String title = "A note", body = "";
        BsonDocument meta = held == null ? null : held.getMetadata();
        BsonValue v = meta == null ? null : meta.get(Hunts.META);
        if (v != null && v.isDocument()) {
            BsonDocument d = v.asDocument();
            if (d.containsKey("title") && d.get("title").isString()) title = d.getString("title").getValue();
            if (d.containsKey("body") && d.get("body").isString()) body = d.getString("body").getValue();
            if (d.containsKey("author") && d.get("author").isString() && !d.getString("author").getValue().isEmpty()) {
                body = body + "\n\n" + d.getString("author").getValue();
            }
        }
        return new Page(player, title, body);
    }

    /** The commands the page sends, for the self-test: every value is a plain string. */
    static void commands(UICommandBuilder ui, String title, String body) {
        ui.append(LAYOUT);
        ui.set("#PageTitle.Text", title == null ? "" : title);
        ui.set("#Message.Text", body == null ? "" : body);
        ui.set("#Message.Style.HorizontalAlignment", "Start");
    }

    static final class Page extends CustomUIPage {
        private final String title;
        private final String body;

        Page(PlayerRef player, String title, String body) {
            super(player, CustomPageLifetime.CanDismissOrCloseThroughInteraction);
            this.title = title;
            this.body = body;
        }

        @Override
        public void build(Ref<EntityStore> ref, UICommandBuilder ui, UIEventBuilder events, Store<EntityStore> store) {
            commands(ui, title, body);
        }
    }
}
