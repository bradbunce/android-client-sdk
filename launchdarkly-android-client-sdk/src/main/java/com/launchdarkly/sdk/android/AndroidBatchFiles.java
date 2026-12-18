package com.launchdarkly.sdk.android;

import android.os.ParcelFileDescriptor;

import com.launchdarkly.sdk.clientcore.BatchLocks;

import java.io.File;
import java.io.FileNotFoundException;
import java.nio.channels.FileChannel;

/**
 * Opens stored event batches on Android before API 26, which has no java.nio.file, for the shared
 * {@link BatchLocks}.
 */
final class AndroidBatchFiles {
    private AndroidBatchFiles() {}

    /** Registers the opener. Called before any event store is built; calling it again does nothing new. */
    static void register() {
        BatchLocks.setLegacyOpener(AndroidBatchFiles::openThroughParcelFileDescriptor);
    }

    /** Opens a batch for reading and writing without creating it, on any Android version. */
    static FileChannel openThroughParcelFileDescriptor(File batch) throws FileNotFoundException {
        ParcelFileDescriptor descriptor = ParcelFileDescriptor.open(batch, ParcelFileDescriptor.MODE_READ_WRITE);
        // Closing the channel closes the stream, which closes the descriptor.
        return new ParcelFileDescriptor.AutoCloseOutputStream(descriptor).getChannel();
    }
}
