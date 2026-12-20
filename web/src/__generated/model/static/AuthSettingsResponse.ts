export interface AuthSettingsResponse {
    readonly passwordLoginEnabled: boolean;
    readonly passwordForcedByEnv: boolean;
    readonly passkeyLoginEnabled: boolean;
    readonly passkeyCount: number;
    readonly oidcLoginEnabled: boolean;
    readonly oidcConfigured: boolean;
    readonly oidcBindingCount: number;
    readonly totalOidcBindingCount: number;
}
