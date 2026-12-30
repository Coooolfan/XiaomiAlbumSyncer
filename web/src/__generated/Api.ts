import type {Executor} from './';
import {
    AlbumsController, 
    AssetController, 
    AuthController, 
    CrontabController, 
    FnosController, 
    ICloudController, 
    McpTokenController, 
    OidcController, 
    PasskeyController, 
    ProviderAccountController, 
    QrLoginController, 
    SystemConfigController, 
    TokenController
} from './services/';

export class Api {
    
    readonly albumsController: AlbumsController
    
    readonly assetController: AssetController
    
    readonly authController: AuthController
    
    readonly crontabController: CrontabController
    
    readonly fnosController: FnosController
    
    readonly icloudController: ICloudController
    
    readonly mcpTokenController: McpTokenController
    
    readonly oidcController: OidcController
    
    readonly passkeyController: PasskeyController
    
    readonly providerAccountController: ProviderAccountController
    
    readonly qrLoginController: QrLoginController
    
    readonly systemConfigController: SystemConfigController
    
    readonly tokenController: TokenController
    
    constructor(executor: Executor) {
        this.albumsController = new AlbumsController(executor);
        this.assetController = new AssetController(executor);
        this.authController = new AuthController(executor);
        this.crontabController = new CrontabController(executor);
        this.fnosController = new FnosController(executor);
        this.icloudController = new ICloudController(executor);
        this.mcpTokenController = new McpTokenController(executor);
        this.oidcController = new OidcController(executor);
        this.passkeyController = new PasskeyController(executor);
        this.providerAccountController = new ProviderAccountController(executor);
        this.qrLoginController = new QrLoginController(executor);
        this.systemConfigController = new SystemConfigController(executor);
        this.tokenController = new TokenController(executor);
    }
}