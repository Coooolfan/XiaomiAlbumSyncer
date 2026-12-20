export interface AuthMethodsResponse {
    readonly init: boolean;
    readonly passwordEnabled: boolean;
    readonly passwordForcedByEnv: boolean;
    readonly passkeyEnabled: boolean;
    readonly passkeyAvailable: boolean;
    readonly oidcEnabled: boolean;
    readonly oidcAvailable: boolean;
    readonly oidcDisplayName: string;
}
