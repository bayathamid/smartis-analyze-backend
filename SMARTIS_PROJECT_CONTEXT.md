# مستند مرجع پروژه Smartis -- Microservice Architecture & Trace Explorer

> نسخه مستند: 1.0\
> تاریخ تحلیل: 2026-12-13\
> مبنای تحلیل: سورس‌های `backend.zip` و `frontend.zip` ارائه‌شده در این
> گفتگو\
> وضعیت: تحلیل ایستای سورس؛ برنامه اجرا نشده و صحت خروجی‌ها در برابر
> GitLab زنده آزمایش نشده است.

------------------------------------------------------------------------

## 1. خلاصه اجرایی

**Microservice Architecture & Trace Explorer** یک ابزار تحلیل و مشاهده
معماری نرم‌افزار Smartis است. این ابزار از طریق GitLab REST API به گروه‌ها
و Repositoryهای GitLab متصل می‌شود، فایل‌های سورس و تنظیمات را دریافت
می‌کند و با تحلیل ایستای کد، اطلاعاتی درباره ساختار سرویس‌ها، Endpointها،
وابستگی‌های بین Microserviceها، زیرساخت‌های مشترک و مسیرهای اجرای کد
استخراج می‌کند.

این سامانه علاوه بر تحلیل Backend، قابلیت محدودی برای اتصال جریان
Frontend به Backend دارد؛ در نسخه فعلی این قابلیت مشخصاً برای پروژه
`frontend/payment-app` پیاده‌سازی شده است.

خروجی تحلیل‌ها از طریق REST API در اختیار رابط کاربری React قرار می‌گیرد.
رابط کاربری نمودارها، گزارش‌های انتشار، جستجوی کد، جزئیات Trace و گفت‌وگوی
مبتنی بر هوش مصنوعی را نمایش می‌دهد.

این سامانه **Static Analysis** انجام می‌دهد، نه Distributed Tracing در
زمان اجرا. بنابراین نمودارها و مسیرهای استخراج‌شده بیانگر شواهد قابل
تشخیص از سورس و تنظیمات هستند و لزوماً رفتار واقعی همه درخواست‌ها در محیط
عملیاتی را اثبات نمی‌کنند.

## 2. ساختار کلی معماری

``` text
                         GitLab Server
                              |
                       GitLab REST API v4
                              |
                    +---------------------+
                    | GitlabClient        |
                    | Repository / Blob   |
                    | Groups / Projects   |
                    | Merge Requests      |
                    +---------------------+
                              |
                 Java / Spring Boot Backend
                              |
        +---------------------+----------------------+
        |                     |                      |
        v                     v                      v
 Architecture Analyzer  Merge Report Service  Repository Search
        |                     |                      |
        |                     |                      |
        +----------+----------+----------------------+
                   |
          +--------+---------+
          |                  |
          v                  v
  Dependency Service   Full Stack Trace Service
          |                  |
          v                  v
   Dependency Graph    Frontend-to-Backend Graph
          |
          v
    C4 Diagram Service

          Project Chat Service
                  |
                  v
             Gemini API

                   |
                   v
             REST Controllers
                   |
                   v
          React 19 + TypeScript
                   |
       +-----------+-----------+-----------+
       |           |           |           |
   Deployments Dependencies  Trace     Full Stack
       |           |           |           |
    Search        Chat     C4 Architecture
```

### 2.1 اجزای اصلی

  -----------------------------------------------------------------------
  جزء                                 مسئولیت
  ----------------------------------- -----------------------------------
  GitLab                              منبع اصلی Repositoryها، Branchها،
                                      فایل‌ها و Merge Requestها

  GitlabClient                        ارتباط با GitLab و دریافت اطلاعات
                                      پروژه و محتوای فایل‌ها

  ArchitectureAnalyzerService         تحلیل سورس Backend، کشف Endpoint و
                                      روابط معماری

  GitlabDependencyService             ساخت گراف وابستگی Microserviceها

  GitlabMergeReportService            استخراج آخرین Merge هر مرحله از
                                      چرخه انتشار

  FullStackTraceService               اتصال ساختار Frontend به APIها و
                                      Trace بک‌اند

  C4DiagramService                    تبدیل گراف تحلیل‌شده به نمودارهای C4
                                      و SVG

  RepositorySearchService             ایندکس و جستجوی سورس Repositoryها

  ProjectChatService                  بازیابی منابع مرتبط با سؤال و ارسال
                                      Context به Gemini

  React Frontend                      نمایش گزارش‌ها، گراف‌ها، جستجو و
                                      ابزارهای تحلیل
  -----------------------------------------------------------------------

## 3. تکنولوژی‌ها و وابستگی‌ها

### Backend

-   Java و Spring Boot
-   Spring Web و REST Controllers
-   `RestTemplate` برای ارتباط HTTP با GitLab و سرویس Gemini
-   Jackson برای تبدیل JSON
-   Spring Configuration Properties برای تنظیمات GitLab
-   `ExecutorService` و Thread Pool برای پردازش موازی Repositoryها
-   فایل‌های JSON برای ذخیره Cache و نتایج تحلیل
-   Structurizr DSL و Renderer مبتنی بر C4-PlantUML / Smetana برای تولید
    SVG

### Frontend

-   React 19
-   TypeScript
-   Vite 6
-   `@xyflow/react` برای نمودارهای تعاملی
-   `lucide-react` برای آیکون‌ها
-   CSS اختصاصی برای رابط کاربری و تم روشن/تیره

### هوش مصنوعی

-   Google Gemini API
-   دریافت API Key از تنظیمات Backend
-   بازیابی قطعات مرتبط سورس قبل از ارسال سؤال به مدل

## 4. محدوده Repositoryها و محیط‌ها

### 4.1 گروه‌های GitLab

کد Search گروه‌های زیر را به‌عنوان گزینه‌های قابل انتخاب در نظر می‌گیرد:

-   `frontend`
-   `backend`
-   `Backend-CMS`

تحلیل اصلی Architecture و Trace در نسخه فعلی به پروژه‌های گروه `backend`
محدود است. Repositoryهای تنظیمات و Event Bus نیز برای تکمیل تحلیل
Backend استفاده می‌شوند، اما به‌عنوان Microservice عادی نمایش داده
نمی‌شوند.

گروه‌های `frontend` و `Backend-CMS` در گزارش چرخه انتشار و جستجوی
Repositoryها نیز پشتیبانی می‌شوند. Full Stack Trace در حال حاضر فقط پروژه
`payment-app` را تحلیل می‌کند.

### 4.2 نگاشت Environment به Branch

  Environment   Backend   Backend-CMS   Frontend
  ------------- --------- ------------- -----------
  SIT           `sit`     `sit`         `dev`
  UAT           `uat`     `uat`         `staging`
  PROD          `prod`    `prod`        `prod`

در Architecture Analyzer، Branch پروژه‌های Backend با نام محیط و به‌صورت
حروف بزرگ درخواست می‌شود؛ GitLabClient در صورت عدم تطابق مستقیم، Branch
واقعی را به‌صورت Case-insensitive پیدا می‌کند.

### 4.3 Repositoryهای تنظیمات

Architecture Analyzer دو Repository تنظیمات را به‌صورت ویژه تشخیص می‌دهد:

-   `config-repo-dev`
-   `config-repo-prod`

نگاشت Branch تنظیمات در کد:

  Repository         SIT      UAT     PROD
  ------------------ -------- ------- --------
  config-repo-dev    `SIT`    `SIT`   `SIT`
  config-repo-prod   `PROD`   `UAT`   `PROD`

همچنین Repository مربوط به Event Bus با نام `event-bus` از Branch ثابت
`v4.3.8` خوانده می‌شود.

> این نگاشت‌ها رفتار مشاهده‌شده در کد فعلی هستند؛ در صورت تغییر سیاست
> Branchها باید کد و مستند به‌روزرسانی شوند.

## 5. قابلیت اول: Deployments / Project Lifecycle

### هدف

نمایش وضعیت آخرین Merge Requestهای مهم هر Repository و مشخص کردن آخرین
زمان عبور پروژه از مراحل چرخه انتشار.

### منطق Backend

کلاس اصلی: `GitlabMergeReportService`

این سرویس:

1.  گروه‌های قابل مشاهده در GitLab را دریافت می‌کند.
2.  پروژه‌های گروه‌های `backend`، `Backend-CMS` و `frontend` را جمع‌آوری
    می‌کند.
3.  برای هر پروژه، آخرین Merge Request مطابق Branchهای مورد انتظار را
    پیدا می‌کند.
4.  نتیجه مراحل را در قالب `ProjectLifecycle` برمی‌گرداند.
5.  پروژه‌ها را بر اساس جدیدترین Merge مرتب می‌کند.

### مراحل Backend و Backend-CMS

-   `BRANCH_TO_SIT`
-   `SIT_TO_UAT`
-   `UAT_TO_PROD`

### مراحل Frontend

-   `FEATURE_TO_DEV`
-   `DEV_TO_STAGING`
-   `STAGING_TO_PROD`

در جستجوی Merge Request، در صورت ناقص بودن فیلترهای GitLab یا Proxy،
سرویس یک بار دیگر Merge Requestهای Branch مقصد را دریافت می‌کند و Branch
مبدأ را در سمت برنامه تطبیق می‌دهد. خطای یک پروژه نباید گزارش همه پروژه‌ها
را از بین ببرد.

### API

`GET /api/reports/project-lifecycles`

خروجی شامل اطلاعات پروژه و آخرین Merge هر مرحله است.

## 6. قابلیت دوم: Dependencies

### هدف

نمایش ارتباط واقعی بین Microserviceهای Backend.

### کلاس اصلی

`GitlabDependencyService`

این سرویس گراف وابستگی را از خروجی `ArchitectureAnalyzerService` استخراج
می‌کند؛ بنابراین منطق تشخیص Feign و Resolve کردن مقصد سرویس‌ها در یک نقطه
متمرکز است.

### قاعده تشخیص Dependency

وجود یک Annotation مانند `@FeignClient` به‌تنهایی به معنای Dependency
واقعی نیست.

سیستم ابتدا Feign Client را از سورس تشخیص می‌دهد و سپس بررسی می‌کند آیا
متدی از آن Client در کد واقعاً فراخوانی شده است یا خیر. تنها در صورت
شناسایی فراخوانی واقعی، رابطه ثبت می‌شود.

مقصد Feign با کمک نام سرویس و تنظیمات مرتبط Resolve می‌شود. در روابطی که
مقصد در محدوده پروژه‌های Backend پیدا نشود، Architecture Analyzer می‌تواند
آن را به‌عنوان `EXTERNAL_SERVICE` ثبت کند؛ اما گراف Dependencies فقط
روابط Feign بین Microserviceهای گروه `backend` را نگه می‌دارد.

### خروجی

-   Node: Microservice
-   Edge: رابطه `FEIGN`
-   نام Feign Client و متد فراخوانی‌شده
-   فایل مبدأ
-   Config Reference در صورت قابل استخراج بودن
-   Confidence

### API

`GET /api/reports/project-dependencies?domain=sit&refresh=false`

پارامترها:

-   `domain`: یکی از `sit`, `uat`, `prod`
-   `refresh`: در صورت `true` تحلیل مجدد انجام می‌شود.

### Frontend

فایل `src/App.tsx` و منطق گراف در `src/dependency.ts` از React Flow برای
نمایش ارتباطات استفاده می‌کنند. Nodeها بر اساس سطح وابستگی چیده می‌شوند و
امکان انتخاب و مشاهده جزئیات سرویس وجود دارد.

## 7. قابلیت سوم: Trace و Architecture Analyzer

### هدف

کشف ساختار معماری Backend و دنبال کردن مسیر اجرای قابل استنتاج از یک
HTTP Endpoint به متدها، سرویس‌های دیگر و منابع زیرساختی.

### کلاس مرکزی

`ArchitectureAnalyzerService`

این کلاس مهم‌ترین بخش تحلیلی Backend است.

### 7.1 دریافت سورس

برای هر Environment:

1.  گروه‌ها و پروژه‌های GitLab دریافت می‌شوند.
2.  پروژه‌های گروه Backend به همراه Repositoryهای Config و Event Bus
    انتخاب می‌شوند.
3.  Branch مناسب هر Repository مشخص می‌شود.
4.  درخت Repository دریافت می‌شود.
5.  فایل‌های Java و فایل‌های پیکربندی انتخاب می‌شوند.
6.  محتوای فایل‌ها از طریق Blob SHA دریافت و در حافظه تحلیل می‌شود.

GitLabClient ابتدا Branch را به Commit SHA Resolve می‌کند، سپس Repository
Tree را دریافت می‌کند. محتوای فایل‌ها با Repository Blobs API و Blob SHA
دریافت می‌شود؛ مسیر قدیمی Repository Files عمداً در این پیاده‌سازی استفاده
نمی‌شود.

### 7.2 کشف Endpointها

کد Java با الگوهای متنی و Regex تحلیل می‌شود. Annotationهای Controller و
Mappingهای HTTP برای شناسایی Endpointها استفاده می‌شوند.

اطلاعات استخراج‌شده شامل:

-   HTTP Method
-   URL Path
-   نام متد Controller
-   نام کلاس
-   مسیر فایل

در نتیجه، Endpointها به‌عنوان Nodeهای مستقل به گراف معماری اضافه می‌شوند و
رابطه `EXPOSES` بین Microservice و Endpoint ایجاد می‌شود.

### 7.3 کشف متدها و فراخوانی‌ها

برای متدهای Java، Analyzer اطلاعاتی مانند نام متد، فایل، محل شروع،
فراخوانی‌های تشخیص‌داده‌شده، نوع متغیرها و Branchهای شرطی را استخراج می‌کند.

هنگام درخواست Trace، مسیر تحلیل از Endpoint آغاز می‌شود و به کمک
فراخوانی‌های متدها به عمق بیشتری می‌رود. عمق پیمایش با `MAX_DEPTH` محدود
شده و مجموعه `visited` از پیمایش تکراری جلوگیری می‌کند.

در مسیر Trace ممکن است Nodeهایی از این نوع دیده شوند:

-   `ENDPOINT`
-   `METHOD`
-   شرط‌ها و Branchها
-   فراخوانی Feign
-   عملیات Database
-   عملیات Redis
-   رویدادهای Kafka و منابع مرتبط

برای Feign، متد مقصد در Repository سرویس مقصد جستجو می‌شود و در صورت
شناسایی، Trace به سرویس دیگر ادامه پیدا می‌کند.

### 7.4 کشف زیرساخت

منابع پیکربندی‌شده از فایل‌های YAML و Properties استخراج می‌شوند.

منابعی که در کد شناسایی شده‌اند:

-   Oracle / JDBC
-   MongoDB
-   Redis
-   Kafka Broker
-   MinIO

منابع مشترک با Canonical Endpoint مقایسه و در صورت یکسان بودن به Node
مشترک تبدیل می‌شوند.

علاوه بر اطلاعات Configuration، شواهد کد برای عملیات Database و Redis
نیز استخراج می‌شوند. اگر منبع متناظر در تنظیمات پیدا نشود، Node با وضعیت
unresolved ایجاد می‌شود.

### 7.5 Kafka

Analyzer رویدادهای Kafka را از Producerها و Consumerها استخراج می‌کند.

نمونه‌های شناسایی‌شده در کد:

-   Consumer مبتنی بر `@KafkaListener`
-   Producer مبتنی بر `KafkaTemplate.send` یا `sendDefault`
-   تطبیق Topic بین Producer و Consumer
-   استفاده از Repository مربوط به Event Bus برای Resolve کردن Topic از
    روی Message Type در موارد قابل تشخیص

در گراف، جریان به شکل زیر نمایش داده می‌شود:

`Producer Service → Kafka Topic → Consumer Service`

### 7.6 Endpoint Discovery Diagnostics

API جداگانه‌ای برای بررسی وضعیت تشخیص Endpointهای یک پروژه وجود دارد. این
API از تحلیل کامل Trace مستقل است و اطلاعاتی مانند تعداد فایل‌های Java،
تعداد Controllerها، تعداد متدهای Mapping شده و Warningها را گزارش می‌کند.

این قابلیت برای تشخیص علت خالی بودن فهرست Endpointها در UI مفید است.

### APIهای Trace و Architecture

  Method   Endpoint                               کاربرد
  -------- -------------------------------------- ----------------------------
  GET      `/api/architecture/graph`              دریافت گراف معماری
  GET      `/api/architecture/endpoints`          تشخیص Endpointهای یک پروژه
  GET      `/api/architecture/traces/{traceId}`   تحلیل Trace یک Endpoint

پارامترهای متداول `domain` و `refresh` هستند. برای Endpoint Discovery
پارامتر `projectId` نیز لازم است.

## 8. قابلیت چهارم: C4 Architecture

### هدف

تبدیل اطلاعات استخراج‌شده توسط Architecture Analyzer به نمودارهای معماری
C4.

### کلاس اصلی

`C4DiagramService`

این سرویس از `ArchitectureGraph` استفاده می‌کند و آن را به مدل و DSL مورد
نیاز Renderer تبدیل می‌کند. برای تولید نمودار به Structurizr Server خارجی
وابسته نیست.

### Viewهای موجود

1.  **Landscape:** نمای سطح بالا از سرویس‌ها و زیرساخت‌ها.
2.  **Container:** نمایش Microserviceها و منابعی مانند Database، Redis،
    Kafka و سایر زیرساخت‌ها.
3.  **Component:** نمایش Endpointهای یک Microservice انتخاب‌شده.
4.  **Deployment:** نمای استقرار Containerهای سرویس در Domain انتخابی.

خروجی Diagram به‌صورت SVG برگردانده می‌شود و قابلیت تم روشن و تیره دارد.

### API

-   `GET /api/c4/views`
-   `GET /api/c4/diagram?domain=sit&view=container&dark=true`

پارامترهای Diagram:

-   `domain`
-   `view`
-   `serviceId` برای نمای Component
-   `refresh`
-   `dark`

## 9. قابلیت پنجم: Full Stack Trace

### هدف

اتصال ساختار قابل تشخیص در Frontend به Endpointهای Backend و سپس اتصال
به Trace موجود در Backend.

### محدوده فعلی

این Analyzer در کد فعلی عمداً به پروژه `frontend/payment-app` محدود شده
است.

### نگاشت Environment

  Domain   Branch پروژه payment-app
  -------- --------------------------
  SIT      `dev`
  UAT      `staging`
  PROD     `prod`

### سلسله‌مراتب تحلیل

``` text
Next.js App Router Route
          |
          v
       Feature
          |
          v
   Screen / Modal (View)
          |
          v
   Button / UI Command
          |
          v
    Frontend API Call
          |
          v
    Backend HTTP Endpoint
          |
          v
    Existing Backend Trace
```

### روش استخراج اطلاعات

Analyzer فایل‌های TypeScript و JavaScript پروژه را دریافت می‌کند و موارد
زیر را شناسایی می‌کند:

-   Routeهای Next.js در `src/app/**/page.*` یا ساختار معادل
    `app/**/page.*`
-   Featureها در `features/<feature>`
-   Viewها در مسیرهای `screens` و `modals`
-   Commandها و کنترل‌های UI
-   APIهای RTK Query با `builder.query` و `builder.mutation`
-   فراخوانی‌های ساده `fetch`

برای ارتباط View با فایل‌های دیگر، Importهای نسبی تا عمق محدود دنبال
می‌شوند.

### اتصال به Backend

برای هر API Call، HTTP Method و Path استخراج می‌شود. سپس با Endpointهای
Backend بر اساس HTTP Method و Path نرمال‌شده تطبیق انجام می‌شود. در صورت
تطبیق، Node مربوط به Backend Endpoint ساخته می‌شود و Analyzer، Trace
موجود Backend را نیز فراخوانی می‌کند.

در نتیجه، Full Stack Trace می‌تواند یک گراف از Route و Feature تا عملیات
قابل تشخیص Backend ایجاد کند.

### محدودیت مهم

تطبیق Route در نسخه فعلی مبتنی بر Method و Path نرمال‌شده و قواعد ساده
تطبیق است. این روش معادل تحلیل کامل قرارداد API یا اجرای واقعی درخواست
نیست. URLهای کاملاً پویا، Wrapperهای پیچیده، فراخوانی‌های غیرمستقیم و
الگوهای خارج از Regexهای فعلی ممکن است شناسایی نشوند.

### API

-   `GET /api/fullstack-trace/graph`
-   `POST /api/fullstack-trace/refresh`

پارامترهای اصلی: `domain` و `project`. مقدار پیش‌فرض پروژه `payment-app`
است.

## 10. قابلیت ششم: Repository Search

### هدف

جستجوی متن، نام کلاس، Endpoint، عبارت یا کلید تنظیمات در Repositoryهای
انتخاب‌شده GitLab.

### امکانات

-   انتخاب Environment
-   انتخاب Group
-   انتخاب Project
-   Exact Search
-   Fuzzy Search
-   Case-sensitive / Case-insensitive
-   Whole-word
-   تعیین Similarity Threshold
-   محدودیت تعداد نتایج
-   مشاهده فایل، شماره خط، متن خط و امتیاز
-   لینک مستقیم به فایل در GitLab
-   نمایش Progress پردازش

### الگوریتم کلی

1.  Catalog پروژه‌ها برای Groupهای انتخاب‌شده دریافت می‌شود.
2.  Branch مناسب هر Group تعیین می‌شود.
3.  فایل‌های Repository دریافت می‌شوند.
4.  سورس فایل‌ها Index می‌شود.
5.  جستجو به‌صورت موازی روی پروژه‌ها اجرا می‌شود.
6.  Progress شامل تعداد Group، Project، File و Match گزارش می‌شود.
7.  نتایج بر اساس Score و سپس نام پروژه و فایل مرتب می‌شوند.

Cache جستجو بر اساس Project ID، Branch و Commit SHA ساخته می‌شود؛
بنابراین تغییر Commit باعث ساخت Index جدید می‌شود. Cache این بخش دارای
TTL نیز هست.

مسیرهای `resources/db` و فایل‌های باینری یا فایل‌های با پسوندهای غیرمتنی
مشخص از جستجو کنار گذاشته می‌شوند.

### APIها

  Method   Endpoint                                      کاربرد
  -------- --------------------------------------------- ------------------------
  GET      `/api/search/catalog`                         فهرست گروه‌ها و پروژه‌ها
  POST     `/api/search/repositories/start`              شروع Job جستجو
  GET      `/api/search/repositories/progress/{jobId}`   دریافت Progress
  POST     `/api/search/repositories`                    اجرای جستجوی مستقیم

## 11. قابلیت هفتم: AI Project Chat

### هدف

پاسخ به پرسش‌های زبان طبیعی درباره Repositoryها و معماری پروژه با استفاده
از شواهد سورس.

### کلاس اصلی

`ProjectChatService`

### جریان پردازش

``` text
User Question
      |
      v
Extract Search Terms
      |
      v
Discover GitLab Projects
      |
      v
Search Relevant Source Files
      |
      v
Rank Relevant Snippets
      |
      v
Build Project Context
      |
      v
Call Gemini API
      |
      v
Answer + Source References
```

این سرویس برای هر سؤال، منابع مرتبط را از Repositoryها پیدا می‌کند و
قطعات منتخب سورس را همراه Context به Gemini ارسال می‌کند. در پاسخ، مدل،
تعداد منابع و اطلاعات فایل‌های مورد استفاده نیز می‌توانند برگردانده شوند.

History مکالمه از Frontend به Backend ارسال می‌شود. رابط کاربری Source
Referenceها را به تفکیک Repository، Group، Branch، File و Line نمایش
می‌دهد.

### تنظیمات

تنظیمات Gemini از سمت Backend خوانده می‌شوند:

-   API Key
-   Base URL
-   Model
-   Maximum Output Tokens
-   Maximum Sources

کلید API نباید در کد Frontend قرار گیرد یا در مستندات منتشر شود.

### API

`POST /api/chat`

## 12. APIهای Backend در یک نگاه

  حوزه                 Method   Path
  -------------------- -------- ---------------------------------------------
  Deployment           GET      `/api/reports/project-lifecycles`
  Dependency           GET      `/api/reports/project-dependencies`
  Architecture         GET      `/api/architecture/graph`
  Endpoint Discovery   GET      `/api/architecture/endpoints`
  Trace                GET      `/api/architecture/traces/{traceId}`
  C4 Views             GET      `/api/c4/views`
  C4 Diagram           GET      `/api/c4/diagram`
  Full Stack Graph     GET      `/api/fullstack-trace/graph`
  Full Stack Refresh   POST     `/api/fullstack-trace/refresh`
  Search Catalog       GET      `/api/search/catalog`
  Search Start         POST     `/api/search/repositories/start`
  Search Progress      GET      `/api/search/repositories/progress/{jobId}`
  Search               POST     `/api/search/repositories`
  Project Chat         POST     `/api/chat`

در Controllerهای موجود، CORS با `@CrossOrigin(origins="*")` فعال شده
است.

## 13. ساختار Frontend

فایل‌های شاخص:

``` text
src/
├── App.tsx
├── api.ts
├── types.ts
├── dependency.ts
├── C4ArchitectureView.tsx
├── ProjectChatView.tsx
├── RepositorySearchView.tsx
├── fullstack/
│   └── FullStackTraceView.tsx
├── main.tsx
└── styles.css
```

### مسئولیت فایل‌ها

  -----------------------------------------------------------------------
  فایل                                مسئولیت
  ----------------------------------- -----------------------------------
  `App.tsx`                           Shell اصلی برنامه، Navigation و
                                      صفحات Deployments، Dependencies و
                                      Trace

  `api.ts`                            توابع فراخوانی REST API و Typeهای
                                      مربوط به درخواست‌ها

  `types.ts`                          مدل‌های TypeScript برای Graph،
                                      Trace، Lifecycle و Dependency

  `dependency.ts`                     تبدیل Dependency Graph به Node و
                                      Edgeهای React Flow

  `C4ArchitectureView.tsx`            صفحه نمودارهای C4

  `FullStackTraceView.tsx`            نمایش گراف Full Stack

  `RepositorySearchView.tsx`          رابط جستجوی Repository

  `ProjectChatView.tsx`               رابط گفت‌وگوی AI

  `styles.css`                        استایل‌ها و تم برنامه
  -----------------------------------------------------------------------

در فایل `src/api.ts` آدرس Backend به‌صورت ثابت `http://localhost:8080`
نوشته شده است. در صورت Deploy روی محیط‌های دیگر، این مقدار باید به
تنظیمات محیطی منتقل شود.

## 14. ساختار Backend

``` text
src/main/java/com/shahrtech/gitlabreport/
├── GitlabMergeReportApplication.java
├── chat/
│   ├── ProjectChatController.java
│   ├── ProjectChatModels.java
│   └── ProjectChatService.java
├── client/
│   └── GitlabClient.java
├── config/
│   ├── AppConfig.java
│   └── GitlabProperties.java
├── controller/
│   ├── ArchitectureController.java
│   ├── C4Controller.java
│   ├── DependencyController.java
│   └── ReportController.java
├── fullstack/
│   ├── FullStackTraceController.java
│   ├── FullStackTraceModels.java
│   └── FullStackTraceService.java
├── model/
│   ├── ArchitectureEdge.java
│   ├── ArchitectureGraph.java
│   ├── ArchitectureNode.java
│   ├── DependencyEdge.java
│   ├── DependencyNode.java
│   ├── EndpointDiscoveryResult.java
│   ├── ProjectLifecycle.java
│   ├── TraceDetail.java
│   ├── TraceEntry.java
│   └── ...
├── search/
│   ├── RepositorySearchController.java
│   ├── RepositorySearchModels.java
│   └── RepositorySearchService.java
└── service/
    ├── ArchitectureAnalyzerService.java
    ├── C4DiagramService.java
    ├── GitlabDependencyService.java
    └── GitlabMergeReportService.java
```

### نقش Modelها

Modelهای `ArchitectureGraph`, `ArchitectureNode` و `ArchitectureEdge`
ساختار گراف معماری را تعریف می‌کنند.

`TraceSummary`, `TraceDetail` و `TraceEntry` اطلاعات مربوط به Endpoint و
مسیر Trace را نگه می‌دارند.

`ProjectDependencyGraph`, `DependencyNode` و `DependencyEdge` خروجی بخش
Dependency هستند.

`ProjectLifecycle` و `MergeStage` برای گزارش انتشار استفاده می‌شوند.

## 15. Cache و رفتار Refresh

در پروژه چند نوع Cache وجود دارد:

  -----------------------------------------------------------------------
  حوزه                                نوع Cache مشاهده‌شده
  ----------------------------------- -----------------------------------
  Architecture                        Cache در حافظه و فایل JSON

  Trace                               Cache پایدار Trace در فایل

  Dependencies                        Cache فایل JSON مجزا برای Domain

  Full Stack                          Cache حافظه و JSON

  Repository Search                   Cache ایندکس Repository در حافظه،
                                      بر اساس Commit SHA و TTL

  C4                                  Cache محدود Renderer در کنار Cache
                                      تحلیل معماری
  -----------------------------------------------------------------------

مسیر پایه Cache از Property زیر خوانده می‌شود:

`architecture.cache-dir`

مقدار پیش‌فرض در تنظیمات فعلی:

`.architecture-cache`

### اصل مهم

بسیاری از درخواست‌های عادی از Cache استفاده می‌کنند. برای دریافت تحلیل
جدید از GitLab باید Refresh مناسب فراخوانی شود. در Architecture، Refresh
باعث بازسازی گراف و بی‌اعتبارسازی Traceهای ذخیره‌شده همان Domain می‌شود.

برای Dependency نیز پارامتر `refresh=true` تحلیل معماری را با Refresh
اجرا می‌کند.

## 16. محدودیت‌ها و ملاحظات فنی

این موارد از پیاده‌سازی فعلی قابل استنتاج‌اند و باید هنگام تفسیر خروجی‌ها
در نظر گرفته شوند.

### 16.1 تحلیل ایستا و مبتنی بر Regex

بخش مهمی از Parserهای Java و TypeScript با Regex و پردازش متنی پیاده‌سازی
شده است، نه AST کامل زبان.

پیامدهای احتمالی:

-   برخی ساختارهای پیچیده زبان شناسایی نمی‌شوند.
-   Overload متدها ممکن است به‌طور کامل تفکیک نشوند.
-   فراخوانی‌های غیرمستقیم یا Dynamic ممکن است از دست بروند.
-   Reflection و Proxyهای Runtime به‌طور کامل قابل کشف نیستند.
-   ساخت URL یا Topic در زمان اجرا ممکن است قابل Resolve نباشد.
-   تطبیق مسیر API ممکن است در بعضی موارد بیش از حد ساده باشد.

بنابراین Confidence و Warningهای خروجی باید جدی گرفته شوند.

### 16.2 Trace معادل Runtime Trace نیست

سیستم کد را اجرا نمی‌کند و اطلاعاتی مانند Trace ID واقعی، زمان اجرا،
Latency، تعداد درخواست و مسیر واقعی انتخاب‌شده در Runtime را جمع‌آوری
نمی‌کند.

### 16.3 محدودیت Full Stack

Full Stack Trace فعلاً فقط `payment-app` را پشتیبانی می‌کند. تشخیص Command
و ارتباط آن با View از روی ساختار فایل و Importها انجام می‌شود و یک تحلیل
معنایی کامل از رفتار React نیست.

### 16.4 محدودیت Dependency

در نسخه فعلی گراف Dependency روی روابط Feign واقعی بین پروژه‌های Backend
متمرکز است. همه انواع ارتباط بین سرویس‌ها الزاماً در این گراف پوشش داده
نشده‌اند. Kafka در گراف Architecture تحلیل جداگانه دارد.

### 16.5 وابستگی به دسترسی GitLab

تحلیل به دسترسی Token به Groupها، Projectها، Branchها و Blobها وابسته
است. پروژه یا Branch غیرقابل دسترس می‌تواند باعث ناقص شدن خروجی همان بخش
شود.

### 16.6 Cache

Cache فایل‌محور است و در این سورس سازوکار توزیع‌شده یا هماهنگی Cache بین
چند Instance دیده نمی‌شود. در صورت اجرای چند Replica باید این موضوع بررسی
شود.

## 17. نکات امنیتی مهم

**در فایل `application.yml` موجود در ZIP بک‌اند، مقادیر ظاهراً واقعی برای
GitLab Token و Gemini API Key به‌صورت Plain Text قرار گرفته‌اند.** این
مقادیر عمداً در این مستند بازنویسی نشده‌اند.

اقدامات پیشنهادی فوری:

1.  GitLab Token موجود در فایل را در GitLab باطل و یک Token جدید ایجاد
    کنید.
2.  Gemini API Key موجود را در Google Cloud / Google AI Studio باطل و
    جایگزین کنید.
3.  کلیدها را از فایل‌های Version Control خارج کنید.
4.  از Environment Variable یا Secret Manager استفاده کنید.
5.  دسترسی Tokenها را به حداقل Scope و مدت اعتبار موردنیاز محدود کنید.
6.  اگر فایل در Git History قرار گرفته است، صرفاً حذف آن از آخرین Commit
    کافی نیست؛ تاریخچه و دسترسی‌های قبلی نیز باید بررسی شوند.

همچنین Frontend در حال حاضر Backend را با آدرس ثابت localhost فراخوانی
می‌کند. این مورد برای انتشار روی محیط‌های واقعی باید اصلاح شود.

## 18. راهنمای توسعه و نگهداری

برای توسعه قابلیت‌های جدید، بهتر است مرز مسئولیت‌ها حفظ شود:

-   منطق دریافت GitLab در `GitlabClient` متمرکز بماند.
-   منطق تحلیل معماری در `ArchitectureAnalyzerService` نگهداری شود.
-   Dependency از منطق مشترک Architecture استفاده کند و قواعد تشخیص
    موازی و متناقض ایجاد نشود.
-   قابلیت‌های جدید Full Stack در ماژول `fullstack` توسعه یابند.
-   Controllerها تا حد امکان نازک و فاقد منطق تحلیل باشند.
-   قرارداد API و TypeScript Typeها هم‌زمان به‌روزرسانی شوند.
-   تغییر در الگوریتم Cache با Version مناسب Cache همراه باشد.
-   قابلیت‌های جدید تا حد امکان بدون تغییر رفتار صفحات و سرویس‌های موجود
    اضافه شوند.

### ترتیب پیشنهادی مطالعه کد برای توسعه‌دهنده جدید

1.  `GitlabClient`
2.  `ArchitectureAnalyzerService`
3.  `GitlabDependencyService`
4.  `GitlabMergeReportService`
5.  `C4DiagramService`
6.  `FullStackTraceService`
7.  `RepositorySearchService`
8.  `ProjectChatService`
9.  `src/api.ts`
10. `src/App.tsx` و صفحات مستقل Frontend

## 19. جمع‌بندی محصول

Smartis Trace Explorer یک ابزار تحلیل Repositoryمحور برای شناخت معماری
Smartis است که چند دیدگاه مکمل ارائه می‌کند:

-   **Lifecycle View:** پروژه در چرخه انتشار در چه وضعیتی است؟
-   **Dependency View:** کدام Microservice واقعاً از کدام سرویس استفاده
    می‌کند؟
-   **Trace View:** از یک Endpoint چه مسیرهای قابل تشخیصی در کد وجود
    دارد؟
-   **Architecture View:** سرویس‌ها و منابع زیرساختی چگونه به هم متصل‌اند؟
-   **Full Stack View:** کدام Route و Feature فرانت‌اند به کدام API و
    Backend Endpoint متصل می‌شود؟
-   **Repository Search:** عبارت یا ساختار موردنظر در کدام Repository و
    فایل قرار دارد؟
-   **AI Chat:** با اتکا به قطعات واقعی سورس، پاسخ پرسش‌های معماری و
    کدنویسی چیست؟

در نتیجه، هدف اصلی محصول فراهم کردن یک نمای قابل جستجو و قابل پیمایش از
ساختار و ارتباطات Smartis است؛ از ساختار GitLab و چرخه انتشار تا کد
Frontend، سرویس‌های Backend و زیرساخت‌های مورد استفاده آن‌ها.

------------------------------------------------------------------------

## 20. اطلاعاتی که در تحلیل سورس تأیید نشده‌اند

برای جلوگیری از فرض‌سازی، موارد زیر در این مستند به‌عنوان واقعیت قطعی ذکر
نشده‌اند:

-   صحت اجرای برنامه روی محیط واقعی
-   کامل بودن دسترسی GitLab برای همه گروه‌ها و پروژه‌ها
-   دقت واقعی تمام روابط کشف‌شده در برابر ترافیک Runtime
-   جزئیات CI/CD و روش Deploy
-   Authentication و Authorization کاربران خود Trace Explorer
-   وضعیت تست‌های Unit و Integration
-   سیاست نگهداری و پاک‌سازی فایل‌های Cache در محیط Production

این موارد برای تکمیل مستند عملیاتی و Production Readiness به بررسی
جداگانه نیاز دارند.
