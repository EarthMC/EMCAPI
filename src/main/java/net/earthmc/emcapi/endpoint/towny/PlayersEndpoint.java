package net.earthmc.emcapi.endpoint.towny;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.palmergames.bukkit.towny.TownyAPI;
import com.palmergames.bukkit.towny.TownyEconomyHandler;
import com.palmergames.bukkit.towny.object.Resident;
import com.palmergames.bukkit.towny.object.TownyPermission;
import io.javalin.openapi.ContentType;
import io.javalin.openapi.HttpMethod;
import io.javalin.openapi.OpenApi;
import io.javalin.openapi.OpenApiContent;
import io.javalin.openapi.OpenApiRequestBody;
import io.javalin.openapi.OpenApiResponse;
import io.javalin.openapi.OpenApiSecurity;
import net.earthmc.emcapi.EMCAPI;
import net.earthmc.emcapi.integration.DiscordIntegration;
import net.earthmc.emcapi.integration.Integrations;
import net.earthmc.emcapi.manager.KeyManager;
import net.earthmc.emcapi.util.ContentTypes;
import net.earthmc.emcapi.object.endpoint.PostEndpoint;
import net.earthmc.emcapi.object.optout.OptOutType;
import net.earthmc.emcapi.util.EndpointUtils;
import net.earthmc.emcapi.util.HttpExceptions;
import net.earthmc.emcapi.util.JSONUtil;
import net.earthmc.emcapi.util.Make;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

@OpenApi(
    path = "/v4/players",
    methods = HttpMethod.POST,
    summary = "Query player data",
    security = @OpenApiSecurity(name = "BearerAuth"),
    requestBody = @OpenApiRequestBody(
        description = "Specify a player name or UUID to query",
        required = true,
        content = {
            @OpenApiContent(
                from = ContentTypes.UUIDQuery.class,
                mimeType = ContentType.JSON,
                example = """
                    {
                      "query": "Veyronity"
                    }
                    """
            )
        }
    ),
    responses = {
        @OpenApiResponse(
            status = "200",
            content = {
                @OpenApiContent(
                    from = ContentTypes.Player[].class,
                    mimeType = ContentType.JSON
                )
            },
            description = "When using multi-querying with an array, some may fail silently, as not to disrupt the other successful queries"
        ),
        @OpenApiResponse(
            status = "404",
            description = "If the item(s) in your query (all) return null, a NotFound error is thrown instead of returning an empty array"
        )
    }
)
public class PlayersEndpoint extends PostEndpoint<Resident> {
    private static final Pattern DISCORD_ID_PATTERN = Pattern.compile("^\\d{17,19}$");
    private static final JsonObject EMPTY_STATS = Make.make(() -> {
        JsonObject json = new JsonObject();
        json.addProperty("balance", 0);
        json.addProperty("numFriends", 0);
        return json;
    });
    private static final JsonObject EMPTY_PERMISSION = Make.make(() -> {
        TownyPermission perms = new TownyPermission();
        perms.setAll(false);
        return EndpointUtils.getPermsObject(perms);
    });
    private static final JsonArray EMPTY_ARRAY = new JsonArray(0);
    private final DiscordIntegration integration = Integrations.getIntegration("DiscordSRV");

    public PlayersEndpoint(final EMCAPI plugin) {
        super(plugin);
    }

    @Override
    public Resident getObjectOrNull(@NotNull JsonElement element, @Nullable String key) {
        String string = JSONUtil.getJsonElementAsStringOrNull(element);
        if (string == null) throw HttpExceptions.NOT_A_STRING;

        Resident resident = null;
        if (string.length() == 36) {
            try {
                resident = TownyAPI.getInstance().getResident(UUID.fromString(string));
            } catch (IllegalArgumentException ignored) {}
        } else {
            resident = TownyAPI.getInstance().getResident(string);
        }
        if (resident == null && DISCORD_ID_PATTERN.matcher(string).find()) {
            UUID uuid = integration.getUUID(string);
            if (uuid != null) {
                resident = TownyAPI.getInstance().getResident(uuid);
            }
        }

        return resident;
    }

    @Override
    public JsonElement getJsonElement(@NotNull Resident resident, @Nullable String key) {
        if (plugin.getOptOut().playerOptedOut(resident.getUUID(), OptOutType.TOWNY_RESIDENT) && !resident.getUUID().equals(KeyManager.getKeyOwner(key))) {
            return getOptOutJson(resident);
        }

        JsonObject playerObject = new JsonObject();

        playerObject.addProperty("name", resident.getName());
        playerObject.addProperty("uuid", resident.getUUID().toString());
        playerObject.addProperty("title", resident.getTitle().isEmpty() ? null : resident.getTitle());
        playerObject.addProperty("surname", resident.getSurname().isEmpty() ? null : resident.getSurname());
        playerObject.addProperty("formattedName", resident.getFormattedName());
        playerObject.addProperty("about", resident.getAbout().isEmpty() ? null : resident.getAbout());

        playerObject.add("town", EndpointUtils.getNameAndIdObject(resident.getTownOrNull()));
        playerObject.add("nation", EndpointUtils.getNameAndIdObject(resident.getNationOrNull()));

        JsonObject timestampsObject = new JsonObject();
        timestampsObject.addProperty("registered", resident.getRegistered());
        timestampsObject.addProperty("joinedTownAt", resident.hasTown() ? resident.getJoinedTownAt() : null);
        timestampsObject.addProperty("lastOnline", resident.getLastOnline() != 0 ? resident.getLastOnline() : null);
        playerObject.add("timestamps", timestampsObject);

        JsonObject statusObject = new JsonObject();
        Player player = resident.getPlayer();
        boolean isOnline = player != null && player.isOnline() && player.isVisibleByDefault();
        statusObject.addProperty("isOnline", isOnline && !plugin.getOptOut().playerOptedOut(resident.getUUID(), OptOutType.ONLINE_STATUS));
        statusObject.addProperty("isNPC", resident.isNPC());
        statusObject.addProperty("isMayor", resident.isMayor());
        statusObject.addProperty("isKing", resident.isKing());
        statusObject.addProperty("hasTown", resident.hasTown());
        statusObject.addProperty("hasNation", resident.hasNation());
        playerObject.add("status", statusObject);

        JsonObject statsObject = new JsonObject();
        statsObject.addProperty("balance", TownyEconomyHandler.isActive() ? (resident.isOnline() ? resident.getAccount().getHoldingBalance() : resident.getAccount().getCachedBalance()) : 0);
        statsObject.addProperty("numFriends", resident.getFriends().size());
        playerObject.add("stats", statsObject);

        playerObject.add("perms", EndpointUtils.getPermsObject(resident.getPermissions()));

        JsonObject ranksObject = new JsonObject();
        ranksObject.add("townRanks", getRankArray(resident.getTownRanks()));
        ranksObject.add("nationRanks", getRankArray(resident.getNationRanks()));
        playerObject.add("ranks", ranksObject);

        playerObject.add("friends", EndpointUtils.getResidentArray(resident.getFriends()));

        playerObject.addProperty("discord", integration.getDiscord(resident.getUUID()));

        return playerObject;
    }

    private JsonArray getRankArray(List<String> ranks) {
        JsonArray jsonArray = new JsonArray(ranks.size());

        for (String rank : ranks) {
            jsonArray.add(rank);
        }

        return jsonArray;
    }

    private JsonElement getOptOutJson(@NotNull Resident resident) {
        JsonObject json = new JsonObject();

        json.addProperty("name", resident.getName());
        json.addProperty("uuid", resident.getUUID().toString());
        json.addProperty("title", resident.getTitle().isEmpty() ? null : resident.getTitle());
        json.addProperty("surname", resident.getSurname().isEmpty() ? null : resident.getSurname());
        json.addProperty("formattedName", resident.getFormattedName());
        json.add("about", JsonNull.INSTANCE);

        json.add("town", EndpointUtils.getNameAndIdObject(resident.getTownOrNull()));
        json.add("nation", EndpointUtils.getNameAndIdObject(resident.getNationOrNull()));

        JsonObject timestampsObject = new JsonObject();
        timestampsObject.addProperty("registered", resident.getRegistered());
        timestampsObject.addProperty("joinedTownAt", resident.hasTown() ? resident.getJoinedTownAt() : null);
        timestampsObject.add("lastOnline", JsonNull.INSTANCE);
        json.add("timestamps", timestampsObject);

        JsonObject statusObject = new JsonObject();
        statusObject.addProperty("isOnline", false);
        statusObject.addProperty("isNPC", resident.isNPC());
        statusObject.addProperty("isMayor", resident.isMayor());
        statusObject.addProperty("isKing", resident.isKing());
        statusObject.addProperty("hasTown", resident.hasTown());
        statusObject.addProperty("hasNation", resident.hasNation());
        json.add("status", statusObject);

        json.add("stats", EMPTY_STATS);

        json.add("perms", EMPTY_PERMISSION);

        JsonObject ranksObject = new JsonObject();
        ranksObject.add("townRanks", getRankArray(resident.getTownRanks()));
        ranksObject.add("nationRanks", getRankArray(resident.getNationRanks()));
        json.add("ranks", ranksObject);

        json.add("friends", EMPTY_ARRAY);

        json.add("discord", JsonNull.INSTANCE);

        return json;
    }
}
