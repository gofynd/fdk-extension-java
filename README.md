# fdk-extension-java

FDK Extension Helper Library

#### Initial Setup

1. Create Maven project and add the dependency in the pom.xml

    ```xml
    <dependency>
        <groupId>com.github.gofynd</groupId>
        <artifactId>fdk-extension-java</artifactId>
        <version><LATEST_VERSION></version>
    </dependency>
    ```

2. Add the Jitpack Repo to your root pom.xml:

   ```xml
   <repositories>
        <repository>
            <id>jitpack.io</id>
            <url>https://jitpack.io</url>
        </repository>
    </repositories>
    ```

3. Add Extension specific Configuration properties in application.yml file

    ```yaml
    redis :
      host : 'redis://127.0.0.1:6379'

    ext :
      api_key : <API_KEY>
      api_secret : <API_SECRET>
      base_url : 'https://test.extension.com'
      access_mode : 'offline'
   
   fdk-extension:
      version: '0.5.0'
    ```

4. Create Main Application class and Initialise the Extension using the properties.

```java
@SpringBootApplication
@ComponentScan(basePackages = {"com.fynd.**","com.sdk.**"})
public class EmailExtensionApplication {

   private String CACHE_PREFIX_KEY  = "inv_email";

   @Autowired
   @Qualifier("jedispoolbean")
   JedisPool jedis;

   @Autowired
   ExtensionProperties extensionProperties;

   ExtensionCallback callbacks = new ExtensionCallback((request) -> {
      Session fdkSession = (Session) request.getAttribute("session");
      System.out.println("In Auth callback");
      if(request.getParameter("application_id") != null){
         return extensionProperties.getBaseUrl() + "/company/" + fdkSession.getCompanyId() + "/application/" + request.getParameter("application_id");
      }
      else {
         return extensionProperties.getBaseUrl() + "/company/" + fdkSession.getCompanyId();
      }
   }, (context) -> {
      System.out.println("In install callback");
      return  extensionProperties.getBaseUrl();

   }, (fdkSession) -> {
      System.out.println("In uninstall callback");
      return extensionProperties.getBaseUrl();

   }, (fdkSession) -> {
      System.out.println("In auto-install callback");
      return extensionProperties.getBaseUrl();
   });


   public static void main(String[] args) {
      SpringApplication.run(SampleApplication.class, args);
   }

   @Bean
   public com.fynd.extension.model.Extension getExtension() {
      Extension extension = new Extension();
      return extension.initialize(extensionProperties,
              new RedisStorage(jedis, CACHE_PREFIX_KEY), //BaseStorage is the parent class, any child class can be used here - REDIS / Memory
              callbacks);
   }
    
}
```

5. Define Redis Service which is used to save the intermediate Sessions for each CompanyID

```java
@Service
public class RedisService {

   @Value("${redis.host}")
   private String redisHost;

   JedisPool jedisPool;

   @Bean(name = "jedispoolbean")
   JedisPool getJedis() throws URISyntaxException {
      JedisPoolConfig poolConfig = new JedisPoolConfig();
      poolConfig.setMaxTotal(1100);
      poolConfig.setMaxIdle(16);
      poolConfig.setMinIdle(16);
      poolConfig.setTestOnBorrow(true);
      poolConfig.setTestOnReturn(true);
      poolConfig.setTestWhileIdle(true);
      poolConfig.setJmxEnabled(false);
      poolConfig.setMinEvictableIdleTimeMillis(Duration.ofSeconds(60)
              .toMillis());
      poolConfig.setTimeBetweenEvictionRunsMillis(Duration.ofSeconds(30)
              .toMillis());
      poolConfig.setNumTestsPerEvictionRun(3);
      poolConfig.setBlockWhenExhausted(true);
      jedisPool = new JedisPool(poolConfig, redisHost); //Use SSL if necessary in envs
      return jedisPool;
   }


   @PreDestroy
   public void destroy() {
      System.out.println("Closing the jedis pool connection");
      if (jedisPool != null)
         jedisPool.close();
      jedisPool = null;
   }
}
```

#### How to encrypt stored tokens?

Every time someone opens your extension, the library saves a **session** in your storage. The session holds an `access_token` and, in `offline` mode, a long-lived `refresh_token`. By default these are saved as **plain text**, so anyone who can read your database (or a backup of it) can use them to call Fynd APIs.

Set `ext.token_encryption_key` and the library encrypts them (AES-256-GCM) before they reach your storage.

##### Turn it on

1. Generate a key once and keep it in your secret manager. Never put it in code or in git.

   ```bash
   openssl rand -base64 32
   ```

2. Pass it in `application.yml`:

   ```yaml
   ext :
     api_key : <API_KEY>
     api_secret : <API_SECRET>
     base_url : 'https://test.extension.com'
     access_mode : 'offline'
     token_encryption_key : ${TOKEN_ENCRYPTION_KEY}
   ```

3. Deploy with the **same key on every instance**. They share the same sessions, so a different key means they cannot read each other's data.

If you leave the property out, nothing changes: tokens stay in plain text and a `WARN` is logged at startup. If you set it but the value is empty or not a valid key, the application **refuses to start** instead of silently storing plain text. This also covers a missing environment variable: with `${TOKEN_ENCRYPTION_KEY}` and the variable not defined, Spring passes the text `${TOKEN_ENCRYPTION_KEY}` as the value, and `${TOKEN_ENCRYPTION_KEY:}` (an empty default) gives an empty value. The library rejects both at startup.

The key must be exactly what `openssl rand -base64 32` prints: standard base64, 44 characters, ending in a single `=`. Spaces or a newline at the very start or end are ignored. Anything else stops the application at startup with a clear message, so a damaged key never goes unnoticed: quotes around the key, a stray character or space inside it, a missing or extra `=`, the URL-safe form (`-` and `_`), or a hex key.

##### What is encrypted

Only `access_token` and `refresh_token`. The rest of the session (`company_id`, `organization_id`, `access_mode`, `expires`, ...) stays readable, so you can still look rows up. Online and offline sessions are covered, for both platform and partner extensions.

An encrypted value looks like `enc:v1:default:<iv>:<tag>:<data>`. It is tied to the session it belongs to, so a token copied into another row cannot be decrypted. The format is the same as in `fdk-extension-javascript`.

##### Works with every storage

The encryption happens inside the library, before your storage receives the data. Your storage just saves and returns a different string, so there is nothing to change in it.

| Storage | Where the sessions live | Covered |
|---|---|---|
| `RedisStorage` (standalone, cluster, sentinel) | Redis keys with your prefix | yes |
| `MultiLevelStorage` | Redis (cache) **and** a MongoDB collection (default `fdk_ext_acc_tokens`, or your `collectionName`) | yes, both layers |
| `SQLiteStorage` | table `storage` | yes |
| `MemoryStorage` | in the process | yes |
| Your own class extending `BaseStorage` | wherever you save them | yes |

An encrypted token is longer than a plain one (about a third longer, plus around 60 characters). That fits in Redis and MongoDB, but a fixed-size column such as `VARCHAR(255)` in a custom storage can be too small.

##### Rows you already have (migration)

The library **does not convert existing data on its own**.

- Old plain-text rows stay readable after you turn the option on. Each one is encrypted the next time it is saved: when the user opens the extension, or when an offline token is renewed because your background code used it.
- **Online** sessions expire by themselves after a few hours, and the new ones are written encrypted.
- **Offline** sessions are saved without an expiry. Those of companies that nobody touches stay in plain text until you deal with them: re-save them with your own script, or delete them (the company then opens the extension once to get a new session).
- With `MultiLevelStorage`, clean **both** places. Reads look in Redis first, so a plain row left in Redis keeps being served even after Mongo is fixed. Flushing the Redis keys of your prefix is safe, because the cache refills from Mongo.
- In Redis and in Mongo a session is stored as a JSON **string** (the `value` field of the Mongo document is a string, not an object). A migration script has to parse and rewrite that string.
- Old plain copies can still exist in backups, Redis snapshots and replicas. If you must treat the old tokens as leaked, revoke them as well. Encrypting does not make an already exposed token safe.

##### Before you turn it on

- **Do not lose the key.** If it is lost (or an instance runs with a different key), the stored tokens cannot be read and the library throws `FdkTokenCryptoError: Failed to decrypt stored token`. It never falls back to the unreadable value, and it does not overwrite the row either.
  - Online sessions: the user just logs in again and gets a new session.
  - Offline sessions matter most. Background work (`ExtensionService.getPlatformClient`) returns no client, and opening the extension again also fails for that company while the unreadable row exists. Uninstalling the extension deletes the row even if it cannot be decrypted, then the company can install or open the extension again and a new session is saved.
  - Back the key up like any other secret. An instance running with the wrong key is a configuration mistake: fix the key instead of deleting rows.
- **No going back.** After you enable it, do not run an older library version, because it cannot read encrypted tokens. Back up your session data first.
- **Other code that reads the sessions directly** (reports, scripts, dashboards) will now see `enc:v1:...` instead of tokens.
- Sessions are no longer printed with their tokens when the library logs at `DEBUG` level.

#### How to call platform apis?

To call platform api you need to have instance of `PlatformClient`. Instance holds methods for SDK classes.

extend `BasePlatformController` class to create controller which will add `PlatformClient` in request.

```java
@RestController
@RequestMapping("/api/v1")
@Slf4j
public class PlatformController extends BasePlatformController {


    @GetMapping(value = "/applications", produces = "application/json")
    public ConfigurationPlatformModels.ApplicationsResponse getApplications(HttpServletRequest request) {
        try {
            PlatformClient platformClient = (PlatformClient) request.getAttribute("platformClient");
            ConfigurationPlatformModels.ApplicationsResponse applications
                    = platformClient.configuration.getApplications(1, 100, "");

            return applications;

        } catch (Exception e) {
            System.out.println(e.getMessage());
            throw new RuntimeException(e);
        }

    }
}
```

#### How to get platformClient for offline access_mode?

To obtain the `PlatformClient` for offline access mode in your Java extension, use the provided `ExtensionService` class.
This example demonstrates how to retrieve applications using the obtained `PlatformClient`

```java
@RestController
@RequestMapping("/api/v1")
public class ExampleOfflineAccessMode {

    @Autowired
    ExtensionService extensionService;

    @GetMapping(value = "/applications", produces = "application/json")
    public ConfigurationPlatformModels.ApplicationsResponse getApplications() {
        try {
            String companyId = "1";
            PlatformClient platformClient = extensionService.getPlatformClient(companyId);

            return platformClient.configuration.getApplications(1, 100, "");

        } catch (Exception e) {
            System.out.println(e.getMessage());
            throw new RuntimeException(e);
        }
    }
}
```

#### How to get partnerClient for offline access_mode?

To obtain the `PartnerClient` for offline access mode in your Java extension, use the provided `ExtensionService` class.
This example demonstrates how to retrieve response time using the obtained `PartnerClient`

```java
@RestController
@RequestMapping("/api/v1")
public class ExampleOfflineAccessMode {

    @Autowired
    ExtensionService extensionService;

    @GetMapping(value = "/response-time", produces = "application/json")
    public WebhookPartnerModels.ResponseTimeTs getResponseTime() {
        try {
            String organizationId = "64b0e718f56860951c34d735";
            PartnerClient partnerClient = extensionService.getPartnerClient("64b0e718f56860951c34d735");
            WebhookPartnerModels.ResponseTimeTs  responseTime = partnerClient.webhook.responseTimeSummary(
                   "66c5b90b2d58ee212f3891f8",
                   "2024-11-18T11:38:44+05:30",
                   "2024-11-18T14:38:44+05:30"
            );

            return responseTime;

        } catch (Exception e) {
            System.out.println(e.getMessage());
            throw new RuntimeException(e);
        }
    }
}
```

#### How to call partner apis?

To call partner api you need to have instance of `PartnerClient`. Instance holds methods for SDK classes.

extend `BasePartnerController` class to create controller which will add `PartnerClient` in request.

```java
@RestController
@RequestMapping("/api/v1")
@Slf4j
public class PartnerController extends BasePartnerController {    

    @GetMapping(value = "/orgThemes", produces = "application/json")
    public ThemePartnerModels.MarketplaceThemeSchema getOrgThemes(HttpServletRequest request) {
        try {
            PartnerClient partnerClient = (PartnerClient) request.getAttribute("partnerClient");
            ThemePartnerModels.MarketplaceThemeSchema orgThemes = partnerClient.theme.getOrganizationThemes("published", null, null);

            return orgThemes;

        } catch (Exception e) {
            System.out.println(e.getMessage());
            throw new RuntimeException(e);
        }

    }
}
```

#### How to register for Webhook Events?

Webhook events can be helpful to handle tasks when certain events occur on platform. You can subscribe to such events by passing **webhook** in Extension Configuration Property

1. Add the Configuration property in application yaml File

```yaml
ext :
   api_key : <API_KEY>
   api_secret : <API_SECRET>
   base_url : "https://test.extension.com"
   access_mode : "offline"
   webhook:
      api_path: "/webhook" #<POST API URL>
      notification_email: <EMAIL_ID>
      subscribe_on_install: false, #optional. Default true
      subscribed_saleschannel: 'specific' #Optional. Default all
      marketplace: true, # to receive marketplace saleschannel events. Only allowed when subscribed_saleschannel is set to specific
      event_map:
         - name: 'product/update'
           handler: productCreateHandler #Make sure this matches the Component Bean name
           category: 'company'
           version: '1'
           provider: 'rest' # If not provided, Default is 'rest'
         - name: 'product/delete'
           handler: productDeleteHandler
           category: 'company'
           version: '1'
           provider: 'kafka'
         - name: "brand/create"
           topic: "company-brand-create"
           category: "company"
           version: 1
           provider: "pub_sub"
         - name: "extension/install"
           queue: "extension-install"
           workflow_name: "extension"
           version: 1
           provider: "temporal"
         - name: "location/create"
           queue: "company-location-create"
           category: "company"
           version: 1
           provider: "sqs"
         - name: "product-size/create"
           event_bridge_name: "company-product-size-create"
           category: "company"
           version: 1
           provider: "event_bridge"
```

2. Create Handlers for each event which is mentioned in the Event Map (as specified above)

```java
@Component("productCreateHandler")
public class ProductCreateHandler implements com.fynd.extension.middleware.EventHandler {

   @Override
   public void handle(String eventName, Object body, String companyId, String applicationId) {
      // Code to handle webhook event
   }
}
```

> By default all webhook events all subscribed for all companies whenever they are installed. To disable this behavior set `subscribe_on_install` to `false`. If `subscribe_on_install` is set to false, you need to manually enable webhook event subscription by calling `syncEvents` method of `webhookRegistry`

There should be view on given api path to receive webhook call. It should be `POST` api path. Api view should call `processWebhook` method of `webhookRegistry` object available under `fdkClient` here.

> Here `processWebhook` will do payload validation with signature and calls individual handlers for event passed with webhook config.

```java
@CrossOrigin(origins = "*")
@RestController
@RequestMapping()
@Slf4j
public class WebhookController {

   @Autowired
   WebhookService webhookService;

   @PostMapping(path = "/webhook")
   public Map<String, Boolean> receiveWebhookEvents(HttpServletRequest httpServletRequest) {
      try {
         webhookService.processWebhook(httpServletRequest);
         return Collections.singletonMap("success", true);
      } catch (Exception e) {
         log.error("Exception occurred", e);
         return Collections.singletonMap("success", false);
      }
   }
}
```

> Setting `subscribed_saleschannel` as "specific" means, you will have to manually subscribe saleschannel level event for individual saleschannel. Default value here is "all" and event will be subscribed for all sales channels.

> For enabling events manually use function `enableSalesChannelWebhook`
>
> To disable receiving events for a saleschannel use function `disableSalesChannelWebhook`.


```java
   import com.fynd.extension.model.Extension;
   import com.sdk.platform.PlatformClient;
   import com.fynd.extension.service.WebhookService;
   import jakarta.servlet.http.HttpServletRequest;
   import lombok.extern.slf4j.Slf4j;
   import org.springframework.web.bind.annotation.GetMapping;
   import org.springframework.web.bind.annotation.RequestMapping;
   import org.springframework.web.bind.annotation.RestController;
   
   @RestController
   @RequestMapping("/api")
   @Slf4j
   public class PlatformController extends BasePlatformController {
      @GetMapping(value = "/enableSalesChannelWebhook", produces = "application/json")
      public String getProducts(HttpServletRequest request) {
         try {
            PlatformClient platformClient = (PlatformClient) request.getAttribute("platformClient");
            Extension extension = (Extension) request.getAttribute("extension");
            WebhookService webhookService = extension.getWebhookService();
            webhookService.enableSalesChannelWebhook(platformClient,"66e3b32eca4335d0feff486c");
            return "Webhook enabled successfully!";
         } catch (Exception e) {
            System.out.println(e.getMessage());
            throw new RuntimeException(e);
         }

      }
    }

```

#### How to register for Webhook Events?

A filter and reducer can be provided to refine the data delivered for each subscribed event. The Filter functionality allows selective delivery of data by specifying conditions based on JSONPath queries and logical operators. Reducer allow customization of the payload structure by specifying only the fields needed by the subscriber. The reducer extracts fields from the event’s data and restructures them as needed.

```yaml
ext :
   api_key : <API_KEY>
   api_secret : <API_SECRET>
   base_url : "https://test.extension.com"
   access_mode : "offline"
   webhook:
      api_path: "/webhook" #<POST API URL>
      notification_email: <EMAIL_ID>
      subscribe_on_install: false, #optional. Default true
      subscribed_saleschannel: 'specific' #Optional. Default all
      marketplace: true, # to receive marketplace saleschannel events. Only allowed when subscribed_saleschannel is set to specific
      event_map:
         - name: 'product/update'
           handler: productCreateHandler #Make sure this matches the Component Bean name
           category: 'company'
           version: 1
           filters:
            query: "$.brand.uid"
            condition: "(uid) => uid === 130"
           reducer:
            brand_name: "$.brand.name"
```

##### How webhook registry subscribes to webhooks on Fynd Platform?

After webhook config is passed to initialize whenever extension is launched to any of companies where extension is installed or to be installed, webhook config data is used to create webhook subscriber on Fynd Platform for that company.

> Any update to webhook config will not automatically update subscriber data on Fynd Platform for a company until extension is opened atleast once after the update.

Other way to update webhook config manually for a company is to call `syncEvents` function of webhookRegistry.

#### How to create custom storage class?
Custom storage classes expand data storage options beyond default choices like Redis and in-memory storage. You would required to create a custom storage class by extending the base storage class provided by fdk extension java library and implementing required methods as per your chosen database.

```java
import com.fynd.extension.storage.BaseStorage;
public class MyCustomStorage extends BaseStorage {
    private StorgeClient storgeClient;
    // StorgeClient is connection variable to your storage.
    public MyCustomStorage(StorgeClient storgeClient, String prefixKey) {
        super(prefixKey);
        this.storgeClient = storgeClient;
    }

    @Override
    public String get(String key) {
        try (StorgeClient storgeClient = storgeClient.getResource()) {
            return storgeClient.get(super.prefixKey + key);
        }
    }
    
    //  All of the below methods need to be implemented as per your chosen databse

    public String set(String key, String value) {
        // Implementation of a set method
    }

    public Object del(String key) {
        // Implementation of a del method
    }

    public String setex(String key, int ttl, String value) {
        // Implementation of a setex method
    }

    public String hget(String key, String hashKey) {
        // Implementation of a hget method
    }

    public Object hset(String key, String hashKey, String value) {
        // Implementation of a hset method       
    }

    public Map<String, Object> hgetall(String key) {
        // Implementation of a hgetall method
    }
}

```

