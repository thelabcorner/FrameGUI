package com.thelabcorner.svgstream.stream;

import com.thelabcorner.svgstream.SvgStreamPlugin;
import com.thelabcorner.svgstream.api.StreamConfig;
import com.thelabcorner.svgstream.api.StreamHandle;
import com.thelabcorner.svgstream.api.SvgStreamApi;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class SvgStreamApiImpl implements SvgStreamApi {

    private final SvgStreamPlugin plugin;
    private final Set<StreamHandleImpl> handles = new HashSet<>();

    public SvgStreamApiImpl(final SvgStreamPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public synchronized StreamHandle open(final StreamConfig config) {
        StreamHandleImpl handle = new StreamHandleImpl(plugin, config);
        handles.add(handle);
        return handle;
    }

    public synchronized void unregister(final StreamHandleImpl handle) {
        handles.remove(handle);
    }

    public synchronized java.util.List<StreamHandleImpl> handlesSnapshot() {
        return new ArrayList<>(handles);
    }

    public synchronized void closeAll() {
        List<StreamHandleImpl> copy = new ArrayList<>(handles);
        handles.clear();
        for (StreamHandleImpl h : copy) {
            try {
                h.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
