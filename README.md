Overview
X Media Downloader (XDown) is a dedicated Android media archiving app built to extract, organize, and verify full-resolution photos and videos from X (formerly Twitter). Using an embedded browser with live network interception, it supports both authenticated private accounts and public profiles—automatically routing original-quality files into structured folders while maintaining a permanent memory of every downloaded item.
Key Features
 * Dual Capture Modes (Batch Links & Full-Page Auto-Scroll): Paste multiple post links at once (even without spaces or line breaks) or run automated full-page profile scraping with switchable Slow Scroll and Jump to End modes plus a live Custom Delay timer.
 * Uncapped Original & 4K Media Extraction: Rewrites image URLs to ?format=<ext>&name=orig to retrieve the uncompressed master file (including resolutions above 4096 px) and selects the highest-bitrate MP4 stream per video (up to 4K 3840x2160) rather than timeline thumbnails.
 * Automatic Folder Sorting & Deterministic Naming: Saves files directly to Downloads/XMedia/<Username>/Videos and Pictures using clean, X-ID-based filenames (<Username>_<MediaID>.<ext> for photos and <Username>_vid_<VideoID>.mp4 for videos).
 * Persistent Anti-Duplication Memory: Stores every verified media ID in an internal database (download_history_db.json) independent of your public Downloads folder, preventing redownloads even after you delete files from your gallery or file manager.
 * Interactive 4-Option Duplicate Control: Prompts you with No, Yes (single file once), Yes for batch (current session only), or Yes always (saved in Settings), appending _dup1, _dup2, etc. when redownloads are approved.
 * Post-Download File Verification & Failed Queue: Monitors each transfer until completion, verifies physical file existence, byte integrity, and filename accuracy, and routes any broken downloads to a Failed queue with individual Retry buttons, Retry All, and an Auto-Retry toggle.
 * Low-Storage Monitor (10-Second Auto-Check): Detects insufficient device space before and during downloads, displays a Retry Now / Close alert, and checks free storage via StatFs every 10 seconds to resume automatically once space is freed.
 * Built-In Crash Logger & Persistent App Signature: Captures uncaught exceptions to an exportable diagnostic log and uses a persistent signing certificate so future APK builds install cleanly as in-place updates.
How It Works
 * Authenticated WebView & JavaScript Network Hooks
   When you open a post or profile inside the embedded browser, the app injects a lightweight hook into window.fetch and XMLHttpRequest.prototype.open. Because the browser shares your active X session cookies, private and age-restricted timelines load normally without external API keys.
 * Real-Time Payload Extraction & Quality Upgrading
   As X's timeline loads JSON responses in the background, the injected script scans the raw response text before timeline compression occurs:
   * Images: Extracts every [pbs.twimg.com/media/](https://pbs.twimg.com/media/)<ID> match, strips resolution caps (small, medium, large), and constructs [https://pbs.twimg.com/media/](https://pbs.twimg.com/media/)<ID>?format=<ext>&name=orig.
   * Videos: Groups all [video.twimg.com/*.mp4](https://video.twimg.com/*.mp4) variants by their canonical video ID, calculates pixel area (width × height) from each stream URL, and forwards only the highest-resolution variant to Android via AndroidBridge.onMediaFound().
 * Three-Layer Anti-Duplication Gate
   Before any download is queued, the media URL is normalized into a canonical key (img:<media_id> or vid:<video_id>) and checked against three sequential guards:
   * Layer 1 (Browser Set): window.dispatchedMediaKeys blocks duplicate dispatches during infinite scrolling.
   * Layer 2 (In-Flight Lock): inFlightKeys prevents active downloads from being re-queued if you pause or restart a scan.
   * Layer 3 (Internal History DB + Disk Check): Checks download_history_db.json first (ensuring deleted files remain remembered) and cross-checks MediaStore on disk. If matched, the item triggers the 4-option duplicate policy handler instead of downloading silently.
 * Sorted Enqueueing via Android DownloadManager
   Unique or user-approved items are handed to Android's system DownloadManager with browser User-Agent and Referer headers attached, targeting Downloads/XMedia/<Username>/Videos/ or Pictures/.
 * Progress-Aware Verification & History Commit
   A background coroutine polls DownloadManager every 700 ms, resetting its stall timer whenever COLUMN_BYTES_DOWNLOADED_SO_FAR increases so large 4K videos never time out prematurely. Once STATUS_SUCCESSFUL is reported, the verifier opens the file descriptor to confirm the file exists on disk, meets minimum valid byte thresholds, and matches the expected filename. Verified files are permanently written to download_history_db.json, while incomplete or corrupted files are purged via DownloadManager.remove() and queued for retry.
