package net.earthmc.emcapi;

import com.zaxxer.hikari.HikariConfig;
import dev.warriorrr.inventories.Inventories;
import io.javalin.Javalin;
import io.javalin.http.TooManyRequestsResponse;
import io.javalin.openapi.plugin.OpenApiPlugin;
import io.javalin.openapi.plugin.swagger.SwaggerPlugin;
import com.google.gson.JsonObject;
import io.javalin.util.JavalinLogger;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.earthmc.emcapi.database.APIDatabase;
import net.earthmc.emcapi.database.DatabaseSchema;
import net.earthmc.emcapi.map.MapEndpointManager;
import net.earthmc.emcapi.integration.Integrations;
import net.earthmc.emcapi.manager.Authorisation;
import net.earthmc.emcapi.manager.EndpointManager;
import net.earthmc.emcapi.manager.GUIManager;
import net.earthmc.emcapi.manager.KeyManager;
import net.earthmc.emcapi.manager.OptOut;
import net.earthmc.emcapi.sse.SSEManager;
import net.earthmc.emcapi.sse.listeners.PlayerSSEListener;
import net.earthmc.emcapi.sse.listeners.ShopSSEListener;
import net.earthmc.emcapi.sse.listeners.TownySSEListener;
import net.earthmc.emcapi.command.ApiCommand;
import net.earthmc.emcapi.util.CooldownUtil;
import net.earthmc.emcapi.util.Headers;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.server.Connector;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Server;
import org.jetbrains.annotations.NotNull;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.concurrent.TimeUnit;

public final class EMCAPI extends JavaPlugin {

    private static final String CURRENT_VERSION = "4";

    public static EMCAPI instance;
    private Javalin javalin;
    private final SSEManager sseManager = new SSEManager(this);
    private final APIDatabase database = new APIDatabase();
    private final OptOut optOut = new OptOut(this);
    private final Authorisation auth = new Authorisation(this);
    private final GUIManager guiManager = new GUIManager(this);
    private final MapEndpointManager mapEndpointManager = new MapEndpointManager(this);
    private boolean logWarnings;

    @Override
    public void onLoad() {
        this.logWarnings = getConfig().getBoolean("behaviour.developer_mode");
        JavalinLogger.enabled = logWarnings;
        JavalinLogger.startupInfo = false;
    }

    @Override
    public void onEnable() {
        instance = this;

        loadConfig();
        loadDatabase();

        // Load keys & opt out before the webserver starts
        try {
            KeyManager.loadApiKeys(this);
        } catch (SQLException e) {
            getSLF4JLogger().warn("exception while loading API keys: ", e);
        }
        optOut.loadOptOut();
        auth.loadAuthSettings();

        initialiseJavalin();

        getServer().getPluginManager().registerEvents(new Integrations(), this);

        this.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> event.registrar().register(ApiCommand.create(this), "Allows you to opt in or out of your information being visible in the API."));

        PluginManager pm = getServer().getPluginManager();
        if (pm.isPluginEnabled("Towny")) {
            pm.registerEvents(new TownySSEListener(sseManager), this);
        }
        if (pm.isPluginEnabled("QuickShop-Hikari")) {
            pm.registerEvents(new ShopSSEListener(sseManager), this);
        }
        pm.registerEvents(new PlayerSSEListener(sseManager), this);
        pm.registerEvents(guiManager, this);

        getServer().getAsyncScheduler().runAtFixedRate(this, t -> CooldownUtil.refresh(), 5, 5, TimeUnit.MINUTES);
        Inventories.forPlugin(this).build();
    }

    @Override
    public void onDisable() {
        if (this.sseManager != null) {
            sseManager.shutdown();
        }

        if (javalin != null) {
            javalin.stop();
        }
        database.close();
    }

    private void initialiseJavalin() {
        javalin = Javalin.start(config -> {
            config.jetty.modifyServer(this::disableServerVersionHeader);

            config.registerPlugin(new OpenApiPlugin(openApi -> {
                openApi.withDocumentationPath("/docs");
                openApi.resourceClassLoader = this.getClassLoader();
                openApi.withDefinitionConfiguration((string, builder) -> {
                    builder.info(info -> {
                        info.title("EarthMC API");
                        info.description("The official API for EarthMC");
                        info.contact("EarthMC", "https://earthmc.net/");
                        info.version(getApiVersion());
                    });
                    builder.withBearerAuth();
                });
            }));
            config.registerPlugin(new SwaggerPlugin(swagger -> {
                swagger.documentationPath = "/docs";
                swagger.uiPath = "/ui";
                swagger.title = "EarthMC API Docs";
                swagger.version = BuildConstants.SWAGGER_VERSION; // Needed to properly access webjar
                swagger.resourceClassLoader = this.getClassLoader();
            }));

            config.routes.exception(TooManyRequestsResponse.class, (e, ctx) -> {
                final String retryAfter = e.getDetails().get("retry");
                if (retryAfter != null) {
                    ctx.header("Retry-After", retryAfter);
                }

                final JsonObject body = new JsonObject();
                body.addProperty("status", HttpStatus.TOO_MANY_REQUESTS_429);
                body.addProperty("message", e.getMessage());

                ctx.status(HttpStatus.TOO_MANY_REQUESTS_429);
                ctx.json(body.toString());
            });

            config.routes.exception(Exception.class, (e, ctx) -> {
                // don't cache exceptional responses, i.e. missing an api key.
                ctx.header(Headers.CACHE_CONTROL, "no-store");
                ctx.status(500).json("{\"status\":500,\"message\":\"Internal Server Error\"}");

                if (this.logWarnings) {
                    getSLF4JLogger().warn("An exception occurred while handling {} {}", ctx.method(), ctx.path(), e);
                }
            });

            config.jetty.host = getConfig().getString("networking.host");
            config.jetty.port = getConfig().getInt("networking.port");

            new EndpointManager(this).loadEndpoints(config.routes);
            sseManager.loadSSE(config.routes);
            mapEndpointManager.register(config.routes);
        });
    }

    public void loadConfig() {
        saveDefaultConfig();
        reloadConfig();

        this.logWarnings = getConfig().getBoolean("behaviour.developer_mode");
        JavalinLogger.enabled = this.logWarnings;
    }

    private void loadDatabase() {
        final HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:mysql://" + getConfig().getString("database.host") + ":" + getConfig().getString("database.port") + "/" + getConfig().getString("database.name") + getConfig().getString("database.flags"));
        final String username = getConfig().getString("database.username");
        final String password = getConfig().getString("database.password");

        config.setUsername(username);
        config.setPassword(password);

        config.setMaximumPoolSize(Math.min(1, getConfig().getInt("database.max-pool-size", 1)));
        config.setMinimumIdle(Math.min(0, getConfig().getInt("database.min-pool-size", 0)));
        config.setPoolName("EMCAPI");

        try {
            database.start(config);

            try (final Connection connection = database.getConnection()) {
                DatabaseSchema.createTables(connection);
            } catch (SQLException e) {
                getSLF4JLogger().warn("Failed to create default tables", e);
            }
        } catch (SQLException e) {
            if (!"root".equals(username) || !"".equals(password)) {
                getSLF4JLogger().warn("Failed to start datasource", e);
            }
        } catch (ReflectiveOperationException e) {
            getSLF4JLogger().warn("Failed to find embedded sql driver", e);
        }
    }

    private void disableServerVersionHeader(final Server server) {
        for (Connector conn : server.getConnectors()) {
            conn.getConnectionFactories().stream()
                    .filter(cf -> cf instanceof HttpConnectionFactory)
                    .forEach(cf -> ((HttpConnectionFactory) cf)
                            .getHttpConfiguration().setSendServerVersion(false));
        }
    }

    @NotNull
    public Javalin getJavalin() {
        return javalin;
    }

    public String getURLPath() {
        return "v" + getApiVersion();
    }

    public String getApiVersion() {
        return CURRENT_VERSION;
    }

    public APIDatabase getDatabase() {
        return database;
    }

    public OptOut getOptOut() {
        return optOut;
    }

    public Authorisation getAuth() {
        return auth;
    }

    public GUIManager getGUIManager() {
        return guiManager;
    }
}
