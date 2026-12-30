import type {Executor} from '../';
import type {AuthMethodsResponse, AuthSettingsResponse, AuthSettingsUpdateRequest} from '../model/static/';

export class AuthController {
    
    constructor(private executor: Executor) {}
    
    readonly getAuthMethods: () => Promise<
        AuthMethodsResponse
    > = async() => {
        let _uri = '/api/auth/methods';
        return (await this.executor({uri: _uri, method: 'GET'})) as Promise<AuthMethodsResponse>;
    }
    
    readonly getAuthSettings: () => Promise<
        AuthSettingsResponse
    > = async() => {
        let _uri = '/api/auth/settings';
        return (await this.executor({uri: _uri, method: 'GET'})) as Promise<AuthSettingsResponse>;
    }
    
    readonly updateAuthSettings: (options: AuthControllerOptions['updateAuthSettings']) => Promise<
        AuthSettingsResponse
    > = async(options) => {
        let _uri = '/api/auth/settings';
        return (await this.executor({uri: _uri, method: 'POST', body: options.body})) as Promise<AuthSettingsResponse>;
    }
}

export type AuthControllerOptions = {
    'getAuthMethods': {}, 
    'getAuthSettings': {}, 
    'updateAuthSettings': {
        readonly body: AuthSettingsUpdateRequest
    }
}
