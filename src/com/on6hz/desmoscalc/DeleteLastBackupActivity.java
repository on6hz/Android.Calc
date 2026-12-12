package com.on6hz.desmoscalc;

import android.app.Activity;
import android.os.Bundle;

/**
 * Headless activity invoked by the "Del last backup" dynamic launcher shortcut.
 * Removes the most recent timestamped backup folder and exits immediately.
 */
public class DeleteLastBackupActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        new BackupManager(this).deleteLatestBackup();
        finish();
    }
}
