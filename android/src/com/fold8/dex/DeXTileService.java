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
        boolean currentlyActive = DeXController.isDeXMarkedActive(this);
        Tile tile = getQsTile();
        if (!currentlyActive) {
            if (tile != null) {
                tile.setState(Tile.STATE_ACTIVE);
                tile.setSubtitle(DeXController.tr("Đang kết nối...", "Connecting..."));
                tile.updateTile();
            }
            DeXController.startDeXAsync(getApplicationContext(), new DeXController.StatusCallback() {
                @Override
                public void onLog(String message) {}

                @Override
                public void onStateChanged(boolean isActive, String statusText) {
                    updateTileState();
                }
            });
        } else {
            if (tile != null) {
                tile.setState(Tile.STATE_INACTIVE);
                tile.setSubtitle(DeXController.tr("Đang tắt...", "Stopping..."));
                tile.updateTile();
            }
            DeXController.stopDeXAsync(getApplicationContext(), new DeXController.StatusCallback() {
                @Override
                public void onLog(String message) {}

                @Override
                public void onStateChanged(boolean isActive, String statusText) {
                    updateTileState();
                }
            });
        }
    }

    private void updateTileState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean active = DeXController.isDeXMarkedActive(this);
        tile.setLabel("Samport DeX");
        tile.setState(active ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setSubtitle(active ? DeXController.tr("Đang bật", "Active") : DeXController.tr("Chạm để bật", "Tap to start"));
        tile.updateTile();
    }
}
