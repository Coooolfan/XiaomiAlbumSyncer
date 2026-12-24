export interface AuthSettingsUpdateRequest {
    readonly passwordLoginEnabled: boolean;
    readonly passkeyLoginEnabled: boolean;
    readonly oidcLoginEnabled: boolean;
}
