import type {Executor} from '../';
import type {
    OidcAuthorizeResponse, 
    OidcBindStartRequest, 
    OidcBindingInfo, 
    OidcBindingRenameRequest, 
    OidcConfigUpdateRequest, 
    OidcConfigView, 
    OidcDiscoveryTestRequest, 
    OidcDiscoveryTestResponse
} from '../model/static/';

export class OidcController {
    
    constructor(private executor: Executor) {}
    
    readonly deleteBinding: (options: OidcControllerOptions['deleteBinding']) => Promise<
        void
    > = async(options) => {
        let _uri = '/api/oidc/bindings/';
        _uri += encodeURIComponent(options.bindingId);
        return (await this.executor({uri: _uri, method: 'DELETE'})) as Promise<void>;
    }
    
    readonly getConfig: () => Promise<
        OidcConfigView
    > = async() => {
        let _uri = '/api/oidc/config';
        return (await this.executor({uri: _uri, method: 'GET'})) as Promise<OidcConfigView>;
    }
    
    readonly listBindings: () => Promise<
        ReadonlyArray<OidcBindingInfo>
    > = async() => {
        let _uri = '/api/oidc/bindings';
        return (await this.executor({uri: _uri, method: 'GET'})) as Promise<ReadonlyArray<OidcBindingInfo>>;
    }
    
    readonly renameBinding: (options: OidcControllerOptions['renameBinding']) => Promise<
        void
    > = async(options) => {
        let _uri = '/api/oidc/bindings/';
        _uri += encodeURIComponent(options.bindingId);
        _uri += '/name';
        return (await this.executor({uri: _uri, method: 'POST', body: options.body})) as Promise<void>;
    }
    
    readonly startBind: (options: OidcControllerOptions['startBind']) => Promise<
        OidcAuthorizeResponse
    > = async(options) => {
        let _uri = '/api/oidc/bind/start';
        return (await this.executor({uri: _uri, method: 'POST', body: options.body})) as Promise<OidcAuthorizeResponse>;
    }
    
    readonly startLogin: () => Promise<
        OidcAuthorizeResponse
    > = async() => {
        let _uri = '/api/oidc/login/start';
        return (await this.executor({uri: _uri, method: 'POST'})) as Promise<OidcAuthorizeResponse>;
    }
    
    readonly testDiscovery: (options: OidcControllerOptions['testDiscovery']) => Promise<
        OidcDiscoveryTestResponse
    > = async(options) => {
        let _uri = '/api/oidc/config/test';
        return (await this.executor({uri: _uri, method: 'POST', body: options.body})) as Promise<OidcDiscoveryTestResponse>;
    }
    
    readonly updateConfig: (options: OidcControllerOptions['updateConfig']) => Promise<
        OidcConfigView
    > = async(options) => {
        let _uri = '/api/oidc/config';
        return (await this.executor({uri: _uri, method: 'POST', body: options.body})) as Promise<OidcConfigView>;
    }
}

export type OidcControllerOptions = {
    'getConfig': {}, 
    'updateConfig': {
        readonly body: OidcConfigUpdateRequest
    }, 
    'testDiscovery': {
        readonly body: OidcDiscoveryTestRequest
    }, 
    'listBindings': {}, 
    'startBind': {
        readonly body: OidcBindStartRequest
    }, 
    'renameBinding': {
        readonly bindingId: number, 
        readonly body: OidcBindingRenameRequest
    }, 
    'deleteBinding': {
        readonly bindingId: number
    }, 
    'startLogin': {}
}
