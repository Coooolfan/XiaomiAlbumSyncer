export interface CrontabConfig {
    readonly expression: string;
    readonly timeZone: string;
    readonly targetPath: string;
    readonly downloadImages: boolean;
    readonly downloadVideos: boolean;
    readonly rewriteExifTime: boolean;
    readonly rewriteExifTimeZone?: string | undefined;
    readonly skipExistingFile: boolean;
    readonly rewriteFileSystemTime: boolean;
    readonly checkSha1: boolean;
    readonly fetchFromDbSize: number;
    readonly downloaders: number;
    readonly adaptiveDownloads: boolean;
    readonly verifiers: number;
    readonly exifProcessors: number;
    readonly reuseExifTool: boolean;
    readonly fileTimeWorkers: number;
    readonly downloadAudios: boolean;
    readonly notify: boolean;
    readonly subscribeCloudEvents: boolean;
}
