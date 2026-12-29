import type {FnosConvertedPathItem} from './';

export interface FnosConvertPathsResponse {
    readonly available: boolean;
    readonly items: ReadonlyArray<FnosConvertedPathItem>;
}
