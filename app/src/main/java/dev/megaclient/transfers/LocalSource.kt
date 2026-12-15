package dev.megaclient.transfers

import java.io.InputStream

/**
 * A file whose bytes are already on the device, wholly or in part: a full-quality photo or text
 * file that was opened, an earlier download, or the parts of a video already streamed. [open]
 * streams the whole file; only the bytes not on the device are fetched, using transfer quota.
 */
class LocalSource(val localBytes: Long, val open: () -> InputStream)
