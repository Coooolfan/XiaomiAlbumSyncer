export interface OidcConfigView {
    readonly displayName: string;
    readonly issuerUrl: string;
    readonly clientId: string;
    readonly hasClientSecret: boolean;
    readonly scopes: string;
    readonly redirectUri: string;
    readonly oidcLoginEnabled: boolean;
    readonly suggestedRedirectUri: string;
}
