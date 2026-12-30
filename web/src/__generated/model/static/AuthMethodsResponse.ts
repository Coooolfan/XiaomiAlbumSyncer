export interface AuthMethodsResponse {
    readonly init: boolean;
    readonly passwordEnabled: boolean;
    readonly passwordForcedByEnv: boolean;
    readonly passkeyEnabled: boolean;
    readonly passkeyAvailable: boolean;
    readonly oidcAvailable: boolean;
    readonly oidcDisplayName: string;
    readonly platform: string;
    readonly gatewayAuth: boolean;
}
