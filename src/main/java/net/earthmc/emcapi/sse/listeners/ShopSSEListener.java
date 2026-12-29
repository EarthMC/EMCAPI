package net.earthmc.emcapi.sse.listeners;

import com.ghostchu.quickshop.api.QuickShopAPI;
import com.ghostchu.quickshop.api.event.Phase;
import com.ghostchu.quickshop.api.event.economy.ShopSuccessPurchaseEvent;
import com.ghostchu.quickshop.api.event.management.ShopCreateEvent;
import com.ghostchu.quickshop.api.event.management.ShopDeleteEvent;
import com.ghostchu.quickshop.api.event.settings.type.ShopPriceEvent;
import com.ghostchu.quickshop.api.obj.QUser;
import com.ghostchu.quickshop.api.shop.Shop;
import com.google.gson.JsonObject;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.object.Resident;
import net.earthmc.emcapi.sse.SSEManager;
import net.earthmc.emcapi.util.EndpointUtils;
import org.bukkit.Location;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.Inventory;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public class ShopSSEListener extends AbstractSSEListener {
    private final Map<UUID, OpenShopStock> openShopStocks = new ConcurrentHashMap<>();

    private record OpenShopStock(long shopId, int stock) {}

    public ShopSSEListener(SSEManager sseManager) {
        super(sseManager);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShopPurchase(ShopSuccessPurchaseEvent event) {
        Shop shop = event.getShop();
        UUID owner = shop.getOwner().getUniqueId();
        if (owner == null) {
            return;
        }

        boolean isSelling = shop.isSelling();
        String purchaser = getPlayerName(event.getPurchaser());
        JsonObject saleMessage = new JsonObject();
        saleMessage.add("shop", EndpointUtils.getShopObject(shop));
        saleMessage.addProperty("amount", event.getAmount());
        if (isSelling) {
            saleMessage.addProperty("buyer", purchaser);
            sse.sendEvent("ShopSoldItem", saleMessage, owner);
        } else {
            saleMessage.addProperty("seller", purchaser);
            sse.sendEvent("ShopBoughtItem", saleMessage, owner);
        }

        checkOwnerBalance(owner);
        checkShopOut(shop);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShopCreate(ShopCreateEvent event) {

        if (!event.isPhase(Phase.POST)) {
            return;
        }

        Shop shop = event.shop().orElse(null);
        if (shop == null) {
            return;
        }
        UUID owner = shop.getOwner().getUniqueId();
        if (owner == null ) {
            return;
        }

        JsonObject message = new JsonObject();
        message.add("shop", EndpointUtils.getShopObject(shop));
        sse.sendEvent("ShopCreated", message, owner);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShopDelete(ShopDeleteEvent event) {
        Shop shop = event.shop().orElse(null);
        if (shop == null) {
            return;
        }
        if (!event.isPhase(Phase.POST)) {
            return;
        }
        UUID owner = shop.getOwner().getUniqueId();
        if (owner == null) return;

        JsonObject message = new JsonObject();
        message.add("shop", EndpointUtils.getShopObject(shop));
        sse.sendEvent("ShopDeleted", message, owner);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShopPriceChange(ShopPriceEvent event) {
        // only fire on POST when the change has actually gone through
        if (!event.isPhase(Phase.POST)) {
            return;
        }

        Shop shop = event.shop();
        if (shop == null) {
            return;
        }

        JsonObject change = new JsonObject();
        change.addProperty("old", event.old());
        change.addProperty("new", event.updated());
        JsonObject changes = new JsonObject();
        changes.add("price", change);
        sendShopUpdate(shop, "price", changes);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInventoryOpen(InventoryOpenEvent event) {
        Shop shop = getShop(event.getInventory());
        if (shop == null) {
            return;
        }

        openShopStocks.put(event.getPlayer().getUniqueId(), new OpenShopStock(shop.getShopId(), getStock(shop)));
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onInventoryClose(InventoryCloseEvent event) {
        Shop shop = getShop(event.getInventory());
        if (shop == null) {
            return;
        }

        UUID playerId = event.getPlayer().getUniqueId();
        OpenShopStock previous = openShopStocks.get(playerId);
        if (previous == null || previous.shopId() != shop.getShopId()) {
            return;
        }
        openShopStocks.remove(playerId, previous);

        int stock = getStock(shop);
        if (stock == previous.stock()) {
            return;
        }

        JsonObject change = new JsonObject();
        change.addProperty("old", previous.stock());
        change.addProperty("new", stock);
        JsonObject changes = new JsonObject();
        changes.add("stock", change);
        sendShopUpdate(shop, "stock", changes);
    }

    private void sendShopUpdate(Shop shop, String type, JsonObject changes) {
        UUID owner = shop.getOwner().getUniqueId();
        if (owner == null) {
            return;
        }

        JsonObject message = new JsonObject();
        message.add("shop", EndpointUtils.getShopObject(shop));
        message.addProperty("type", type);
        message.add("changes", changes);
        sse.sendEvent("ShopUpdated", message, owner);
    }

    private Shop getShop(Inventory inventory) {
        Location location = inventory.getLocation();
        if (location == null) {
            return null;
        }
        return QuickShopAPI.getInstance().getShopManager().getShopIncludeAttached(location);
    }

    private int getStock(Shop shop) {
        return shop.isSelling() ? shop.getRemainingStock() : shop.getRemainingSpace();
    }

    private void checkOwnerBalance(UUID owner) {
        Resident res = TownyAPI.getInstance().getResident(owner);
        if (res == null || res.getAccount().getHoldingBalance() > 0) return;

        sse.sendEvent("ShopOutOfGold", new JsonObject(), owner);
    }

    private void checkShopOut(Shop shop) {
        boolean isSelling = shop.isSelling();
        if (isSelling && shop.getRemainingStock() > 0 || !isSelling && shop.getRemainingSpace() > 0) {
            return;
        }
        JsonObject alertMessage = new JsonObject();
        alertMessage.addProperty("action", isSelling ? "out_of_stock" : "out_of_space");
        alertMessage.add("shop", EndpointUtils.getShopObject(shop));
        sse.sendEvent("ShopOutOf" + (isSelling ? "Stock" : "Space"), alertMessage, shop.getOwner().getUniqueId());
    }

    private String getPlayerName(QUser user) {
        String name = user.getUsername();
        if (name != null) {
            return name;
        }
        UUID uuid = user.getUniqueId();
        if (uuid == null) {
            return "Unknown player";
        }
        Resident res = TownyAPI.getInstance().getResident(uuid);
        if (res != null) {
            return res.getName();
        } else {
            return "Unknown player (" + uuid + ")";
        }
    }
}
