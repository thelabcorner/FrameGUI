package com.thelabcorner.svgstream;

import com.loohp.imageframe.objectholders.ImageMapLoaders;
import com.thelabcorner.svgstream.api.SvgStreamApi;
import com.thelabcorner.svgstream.stream.StreamedImageMapLoader;
import com.thelabcorner.svgstream.stream.SvgStreamApiImpl;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * ImageFrameSvgStream add-on plugin. Hard-depends on ImageFrame
 * (paper-plugin.yml: {@code required: true, join-classpath: true}): when
 * ImageFrame is absent Paper refuses to enable this plugin with a clear
 * dependency message — the library never half-works without it.
 *
 * <p>Registers the {@code crash:live_wall} streamed-map loader (identifier
 * kept from the original Crash implementation so existing stored walls
 * load unchanged) and exposes {@link SvgStreamApi} via the Bukkit
 * ServicesManager.</p>
 */
public final class SvgStreamPlugin extends JavaPlugin {

    private static SvgStreamPlugin instance;

    private SvgStreamApiImpl api;
    private StreamedImageMapLoader loader;
    private ExecutorService setupExecutor;

    @Override
    public void onLoad() {
        instance = this;
        try {
            loader = ImageMapLoaders.registerLoader(new StreamedImageMapLoader());
            getLogger().info("Registered streamed ImageMapLoader with ImageFrame (" + loader.getIdentifier().asString() + ").");
        } catch (Throwable t) {
            getLogger().severe("Failed to register streamed ImageMapLoader (is ImageFrame present and joined?): " + t);
        }
    }

    @Override
    public void onEnable() {
        if (getServer().getPluginManager().getPlugin("ImageFrame") == null) {
            getLogger().severe("ImageFrame is required but not present; disabling ImageFrameSvgStream.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        setupExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "SvgStream-Setup");
            t.setDaemon(true);
            return t;
        });
        api = new SvgStreamApiImpl(this);
        getServer().getPluginManager().registerEvents(
                new com.thelabcorner.svgstream.stream.StreamClickListener(api), this);
        com.thelabcorner.svgstream.stream.StreamPointerListener pointerListener =
                new com.thelabcorner.svgstream.stream.StreamPointerListener(api);
        getServer().getPluginManager().registerEvents(pointerListener, this);
        pointerListener.startPolling(this);
        getServer().getServicesManager().register(SvgStreamApi.class, api, this, ServicePriority.Normal);
        getLogger().info("ImageFrameSvgStream enabled (SVG static/SMIL + animated frame streaming).");
    }

    @Override
    public void onDisable() {
        if (api != null) {
            api.closeAll();
            api = null;
        }
        if (setupExecutor != null) {
            setupExecutor.shutdownNow();
            setupExecutor = null;
        }
        instance = null;
    }

    public static SvgStreamPlugin getInstance() {
        return instance;
    }

    public SvgStreamApi getApi() {
        return api;
    }

    public StreamedImageMapLoader getLoader() {
        return loader;
    }

    public ExecutorService getSetupExecutor() {
        if (setupExecutor == null) {
            setupExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "SvgStream-Setup");
                t.setDaemon(true);
                return t;
            });
        }
        return setupExecutor;
    }
}
