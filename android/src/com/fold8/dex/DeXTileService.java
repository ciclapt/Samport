package com.fold8.dex;

import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

public final class DeXTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        updateTileState();
    }

    @Override
    public void onClick() {
        super.onClick();
        boolean currentlyReady = DeXController.isRemoteReady(this);
        int mode = DeXController.getSelectedWfdMode(this);
        String modeLabel = (mode == 0) ? "Mirror" : "DeX";
        if (!currentlyReady) {
            DeXController.setRemoteReady(this, true);
            DeXBridgeService.startIfEnabled(this);
            DeXController.syncRemoteConfigToDaemon(this);
            DeXController.logPhoneAction("TILE", "QS Tile tapped -> Phone READY (" + modeLabel + ")");
        } else {
            DeXController.setRemoteReady(this, false);
            DeXController.setDeXMarkedActive(this, false);
            DeXController.logPhoneAction("TILE", "QS Tile tapped -> Phone NOT READY");
            new Thread(() -> {
                DeXController.sendLocalDaemonCommand("SET_REMOTE_CONFIG:0:" + mode, 1200);
                DeXController.sendLocalDaemonCommand("STOP_WFD_DEX", 2500);
                DeXController.sendUdpToMac(getApplicationContext(), "FOLD8_WFD_STOPPED");
            }, "SamportTileStop").start();
        }
        DeXBridgeService.notifyTileUpdate(this);
        updateTileState();
    }

    private void updateTileState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean ready = DeXController.isRemoteReady(this);
        boolean active = DeXController.isDeXMarkedActive(this);
        String modeLabel = (DeXController.getSelectedWfdMode(this) == 0) ? "Mirror" : "DeX";
        tile.setLabel("Samport");
        tile.setState(ready ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (active && ready) {
            tile.setSubtitle(DeXController.tr("Đang kết nối (" + modeLabel + ")", "Active (" + modeLabel + ")"));
        } else if (ready) {
            tile.setSubtitle(DeXController.tr("Sẵn sàng (" + modeLabel + ")", "Ready (" + modeLabel + ")"));
        } else {
            tile.setSubtitle(DeXController.tr("Chạm để sẵn sàng", "Tap to start"));
        }
        tile.updateTile();
    }
}
