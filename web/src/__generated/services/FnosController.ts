import type {Executor} from '../';
import type {
    FnosConvertPathsRequest,
    FnosConvertPathsResponse,
    FnosSharedFoldersResponse
} from '../model/static/';

export class FnosController {

    constructor(private executor: Executor) {}

    readonly convertPaths: (options: FnosControllerOptions['convertPaths']) => Promise<
        FnosConvertPathsResponse
    > = async(options) => {
        let _uri = '/api/fnos/convert-paths';
        return (await this.executor({uri: _uri, method: 'POST', body: options.body})) as Promise<FnosConvertPathsResponse>;
    }

    readonly getSharedFolders: () => Promise<
        FnosSharedFoldersResponse
    > = async() => {
        let _uri = '/api/fnos/shared-folders';
        return (await this.executor({uri: _uri, method: 'GET'})) as Promise<FnosSharedFoldersResponse>;
    }
}

export type FnosControllerOptions = {
    'getSharedFolders': {},
    'convertPaths': {
        readonly body: FnosConvertPathsRequest
    }
}
