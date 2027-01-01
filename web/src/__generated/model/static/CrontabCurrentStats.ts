export interface CrontabCurrentStats {
    readonly ts?: string | undefined;
    readonly assetCount?: number | undefined;
    readonly downloadCompletedCount?: number | undefined;
    readonly sha1VerifiedCount?: number | undefined;
    readonly exifFilledCount?: number | undefined;
    readonly fsTimeUpdatedCount?: number | undefined;
    readonly downloadedBytes?: number | undefined;
    readonly bytesPerSecond?: number | undefined;
    readonly activeDownloads?: number | undefined;
    readonly downloadLimit?: number | undefined;
    readonly adaptiveDownloads?: boolean | undefined;
    readonly historyId?: number | undefined;
    readonly jvmMode?: string | undefined;
}
