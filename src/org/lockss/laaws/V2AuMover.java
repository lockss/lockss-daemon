/*

Copyright (c) 2021-2026 Board of Trustees of Leland Stanford Jr. University,
all rights reserved.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.  IN NO EVENT SHALL
STANFORD UNIVERSITY BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR
IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.

Except as contained in this notice, the name of Stanford University shall not
be used in advertising or otherwise to promote the sale, use or other dealings
in this Software without prior written authorization from Stanford University.

*/
package org.lockss.laaws;

import okhttp3.Interceptor;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.commons.io.FileUtils;
import org.apache.commons.lang3.builder.*;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.time.FastDateFormat;
import org.lockss.app.LockssDaemon;
import org.lockss.config.ConfigManager;
import org.lockss.config.Configuration;
import org.lockss.crawler.CrawlManager;
import org.lockss.daemon.LockssRunnable;
import org.lockss.laaws.MigrationManager.OpType;
import org.lockss.laaws.api.rs.StreamingArtifactsApi;
import org.lockss.laaws.client.ApiException;
import org.lockss.laaws.client.V2RestClient;
import org.lockss.laaws.model.cfg.AuConfigPageInfo;
import org.lockss.laaws.model.cfg.AuConfiguration;
import org.lockss.laaws.model.rs.*;
import org.lockss.metadata.MetadataManager;
import org.lockss.plugin.*;
import org.lockss.poller.PollManager;
import org.lockss.protocol.IdentityManager;
import org.lockss.repository.RepositoryManager;
import org.lockss.servlet.MigrateContent;
import org.lockss.state.AuState;
import org.lockss.util.*;

import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.MalformedURLException;
import java.net.URL;
import java.nio.file.Files;
import java.text.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static java.nio.file.StandardOpenOption.APPEND;
import static java.nio.file.StandardOpenOption.CREATE;
import static org.lockss.laaws.Counters.CounterType;
import static org.lockss.laaws.MigrationConstants.*;

public class V2AuMover {
  private static final Logger log = Logger.getLogger(V2AuMover.class);

  //////////////////////////////////////////////////////////////////////
  // Config params
  //////////////////////////////////////////////////////////////////////

  static final String PREFIX = MigrationManager.PREFIX;

  /**
   * Spec for regex map specifying the maximum number of CU versions to
   * migrate, as a function of the AUID
   */
  public static final String V2_PARAM_MAX_VERSIONS_AUID_MAP =
    PREFIX + "maxVersionsAuidMap";
  public static final List<String> V2_DEFAULT_MAX_VERSIONS_AUID_MAP = null;

  /**
   * If true, only CUs included by crawl rules will be migrated.
   * Probably should always be left false */
  public static final String V2_PARAM_INCLUDED_ONLY =
    PREFIX + "includedOnly";
  public static final boolean V2_DEFAULT_INCLUDED_ONLY = false;

  /**
   * User agent that the migrator will use when connecting to V2 services
   */
  public static final String V2_PARAM_USER_AGENT = PREFIX + "user_agent";
  public static final String V2_DEFAULT_USER_AGENT = "lockss";

  /**
   * Enable debugging for the configuration service network endpoints.
   */
  public static final String DEBUG_CONFIG_REQUEST = PREFIX + "cfg.debug";
  public static final boolean DEFAULT_DEBUG_CONFIG_REQUEST = false;

  /**
   * Enable debugging for the repository service network endpoints.
   */
  public static final String DEBUG_REPO_REQUEST = PREFIX + "repo.debug";
  public static final boolean DEFAULT_DEBUG_REPO_REQUEST = false;

  /**
   * If true, lots of errors will be recorded (for testing UI)
   */
  public static final String PARAM_GENERATE_TEST_ERRORS = PREFIX +
    "generate_test_errors";
  public static final boolean DEFAULT_GENERATE_TEST_ERRORS = false;

  /**
   * If true, compare content (if so configured) even if versions
   * don't line up
   */
  public static final String PARAM_COMPARE_EVEN_IF_VERSION_MISMATCH = PREFIX +
    "compare_even_if_version_mismatch";
  public static final boolean DEFAULT_COMPARE_EVEN_IF_VERSION_MISMATCH = true;

  public static final String EXEC_PREFIX = PREFIX + "executor.";

  /** Select which AUs to use bulk mode for index updates. */
  enum UseBulkMode {
    NEVER,
    ALWAYS,
    NON_SOURCE;        // only for non-source AUs
  }

  /**
   * Use Buik mode ALWAYS, NEVER, or only for NON_SOURCE content.
   * Source AUs typically have a relatively small number of huge files.
   * The benefits of bulk mode are much less because the index update
   * time isn't significant, but the aggregate transfer rate is much
   * higher than typical harvest AUs, which can cause the repo's
   * background temp -> perm WARC copies to fall behind on a slow (e.g.,
   * network) filesystem, causing finishBulk to block for a long time
   * (days), resulting in a long period where a bunch of large artifacts
   * have been copied to permanent WARCs but not indexed.
   */
  public static final String PARAM_USE_BULK_MODE = PREFIX + "useBulkMode";
  public static final UseBulkMode DEFAULT_USE_BULK_MODE = UseBulkMode.NON_SOURCE;

  /**
   * Executor Spec:
   * <tt><i>queue-max</i>;<i>thread-max</i></tt> or
   * <tt><i>queue-max</i>;<i>core-threads</i>;<i>max-threads</i></tt>

   */
  public static final String PARAM_EXECUTOR_SPEC = EXEC_PREFIX + "<name>.spec";

  /**
   * Copy task Executor.  Queue should be large to reduce waiting for
   * bursty CU iterator.
   */
  public static final String PARAM_COPY_EXECUTOR_SPEC =
    EXEC_PREFIX + "copy.spec";
  public static final String DEFAULT_COPY_EXECUTOR_SPEC = "1000;20";

  /**
   * Verify task Executor.  Queue should be large to reduce waiting
   * for bursty CU iterator.
   */
  public static final String PARAM_VERIFY_EXECUTOR_SPEC =
    EXEC_PREFIX + "verify.spec";
  public static final String DEFAULT_VERIFY_EXECUTOR_SPEC = "1000;10";

  /**
   * Copy CU iterators run in this Executor.  Controls the number of
   * AUs running iterators
   */
  public static final String PARAM_COPY_ITER_EXECUTOR_SPEC =
    EXEC_PREFIX + "copyIter.spec";
  public static final String DEFAULT_COPY_ITER_EXECUTOR_SPEC = "1;10";

  /**
   * Retry CU iterators run in this Executor.  Separate from
   * copyIterExecutor to prevent deadlock: if COPY and RETRY shared
   * the same pool, the COPY phase-ending latch's runAtZero callback
   * would try to submit RETRY work back into the pool it's running
   * on, blocking on queue.put() inside its own task when the queue
   * is full.
   */
  public static final String PARAM_RETRY_ITER_EXECUTOR_SPEC =
    EXEC_PREFIX + "retryIter.spec";
  public static final String DEFAULT_RETRY_ITER_EXECUTOR_SPEC = "2;10";

  /**
   * Verify CU iterators run in this Executor.  Controls the number of
   * AUs running iterators
   */
  public static final String PARAM_VERIFY_ITER_EXECUTOR_SPEC =
    EXEC_PREFIX + "verifyIter.spec";
  public static final String DEFAULT_VERIFY_ITER_EXECUTOR_SPEC = "10;16";

  /**
   * Index Executor.  Controls max simulataneous finishBulk operations
   */
  public static final String PARAM_INDEX_EXECUTOR_SPEC =
    EXEC_PREFIX + "index.spec";
  public static final String DEFAULT_INDEX_EXECUTOR_SPEC = "50;5";

  /**
   * State Executor, runs AU state processing.
   */
  public static final String PARAM_STATE_COPY_EXECUTOR_SPEC =
    EXEC_PREFIX + "stateCopy.spec";
  public static final String DEFAULT_STATE_COPY_EXECUTOR_SPEC = "50;10";

  /**
   * Misc Executor, runs finishall.
   */
  public static final String PARAM_MISC_EXECUTOR_SPEC =
    EXEC_PREFIX + "misc.spec";
  public static final String DEFAULT_MISC_EXECUTOR_SPEC = "50;10";

  /**
   * Executor thread timeout
   */
  public static final String PARAM_THREAD_TIMEOUT = PREFIX + "thread.timeout";
  public static final long DEFAULT_THREAD_TIMEOUT = 30 * Constants.SECOND;

  /**
   * Full Executor retry interval
   */
  public static final String PARAM_EXECUTOR_RETRY_INTERVAL =
    PREFIX + "executorRetryInterval";
  public static final long DEFAULT_EXECUTOR_RETRY_INTERVAL = Constants.SECOND;

  /**
   * V2 namespace to migrate into
   */
  public static final String V2_PARAM_NAMESPACE
 = PREFIX + "namespace";
  public static final String V2_DEFAULT_NAMESPACE
 = "lockss";

  /**
   * Repository service port
   */
  public static final String PARAM_RS_PORT = PREFIX + "rs.port";
  public static final int DEFAULT_RS_PORT = 24611;

  /**
   * Configuration service port
   */
  public static final String PARAM_CFG_PORT = PREFIX + "cfg.port";
  public static final int DEFAULT_CFG_PORT = 24612;

  /**
   * Configuration service port
   */
  public static final String PARAM_CFG_UI_PORT = PREFIX + "cfg.ui.port";
  public static final int DEFAULT_CFG_UI_PORT = 24602;

  /**
   * Maximum number of retries for REST request failures
   */
  public static final String PARAM_MAX_RETRY_COUNT = PREFIX + "max.retries";
  public static final int DEFAULT_MAX_RETRY_COUNT = 2;

  /**
   * Backoff between REST request retries
   */
  public static final String PARAM_RETRY_BACKOFF_DELAY = PREFIX + "retry_backoff";
  public static final long DEFAULT_RETRY_BACKOFF_DELAY = 10 * Constants.SECOND;

  /**
   * Connection timeout
   */
  public static final String PARAM_CONNECTION_TIMEOUT =
    PREFIX + "connection.timeout";
  public static final long DEFAULT_CONNECTION_TIMEOUT = 30 * Constants.SECOND;

  /**
   * Read/write timeout
   */
  public static final String PARAM_READ_TIMEOUT = PREFIX + "read.timeout";
  public static final long DEFAULT_READ_TIMEOUT =  1 * Constants.HOUR;

  /**
   * Read/write timeout for long-running REST call, such as
   * finishBulk()
   */
  public static final String PARAM_LONG_READ_TIMEOUT =
    PREFIX + "read.timeout.long";
  public static final long DEFAULT_LONG_READ_TIMEOUT =  12 * Constants.HOUR;

  /**
   * API status connection timeout
   */
  public static final String PARAM_STATUS_CONNECTION_TIMEOUT =
    PREFIX + "statusConnection.timeout";
  public static final long DEFAULT_STATUS_CONNECTION_TIMEOUT =
    5 * Constants.SECOND;

  /**
   * API status Read/write timeout
   */
  public static final String PARAM_STATUS_READ_TIMEOUT = PREFIX + "statusRead.timeout";
  public static final long DEFAULT_STATUS_READ_TIMEOUT =  19 * Constants.SECOND;

  /**
   * API status Read/write timeout
   */
  public static final String PARAM_DB_COPY_TIMEOUT = PREFIX + "dbCopy.timeout";
  public static final long DEFAULT_DB_COPY_TIMEOUT = 3*Constants.DAY;

  /**
   * Path to directory holding daemon logs
   */
  public static final String PARAM_REPORT_DIR =
      ConfigManager.PARAM_PLATFORM_LOG_DIR;
  public static final String DEFAULT_REPORT_DIR = "/tmp";

  /**
   * Migration report file name
   */
  public static final String PARAM_REPORT_FILE = PREFIX + "report.file";
  public static final String DEFAULT_REPORT_FILE = "v2migration.txt";

  /**
   * Error report file name
   */
  public static final String PARAM_ERROR_REPORT_FILE =
    PREFIX + "errorReport.file";
  public static final String DEFAULT_ERROR_REPORT_FILE = "v2migration.err";

  /**
   * If true, partial copies will be done for AUs some of whose
   * content already exists in the V2 repo.  If false, AUs having
   * <i>any</i> content in V2 will be skipped.  <b>Setting this false
   * risks missing some files if migration is reatarted after being
   * interrupted
   */
  public static final String PARAM_CHECK_MISSING_CONTENT =
    PREFIX + "check.missing.content";
  public static final boolean DEFAULT_CHECK_MISSING_CONTENT = true;

  /**
   * If true, the content will be verified after copying
   */
  public static final String PARAM_VERIFY_CONTENT = PREFIX + "verify.content";
  public static final boolean DEFAULT_VERIFY_CONTENT = false;

  /**
   * If true, phase-specific timings will be included with the stats
   */
  public static final String PARAM_DETAILED_STATS = PREFIX + "detailedStats";
  public static final boolean DEFAULT_DETAILED_STATS = true;

  /**
   * Inject an arbitary delay between queueing AUs for migration
   */
  public static final String PARAM_INTER_AU_DELAY = PREFIX + "interAuDelay";
  public static final long DEFAULT_INTER_AU_DELAY = 0;

  volatile long dbCopyTimeout;
  volatile long dbBytesCopied = 0;
  volatile long dbBytesTotal;
  volatile String dbCopyDuration;

  enum UseFetchUrl {
    NONE,
    FINAL_SLASH,
    ALL;
  }

  public static final String PARAM_USE_FETCH_URL = PREFIX + "useFetchUrl";
  public static final UseFetchUrl DEFAULT_USE_FETCH_URL =
    UseFetchUrl.FINAL_SLASH;

  public static final String PARAM_INSTRUMENTATION = PREFIX + "instrumentation";
  public static final boolean DEFAULT_INSTRUMENTATION = false;

  /** Curve controlling number of xferred bytes after which free space
   * will be refetched, as a function of the amount of free space */
  public static final String PARAM_DISK_SPACE_BYTES_CURVE =
    PREFIX + "diskSpaceBytesCurve";
  public static final String DEFAULT_DISK_SPACE_BYTES_CURVE =
    // below 10K: 1K
    "[10000,1000]," +
    // 10K-100K: 10K
    "[10000,10000],[100000,10000]," +
    // 100K-1M: 100K
    "[100000,100000],[1000000,100000]," +
    // 1M-10M: 1M
    "[1000000,1000000],[10000000,1000000]," +
    // 10M0-100M: 10M
    "[10000000,10000000],[100000000,10000000]," +
    // 100M0-1G: 100M
    "[100000000,100000000],[1000000000,100000000]," +
    // 1G-10G: 200M
    "[1000000000,200000000],[10000000000,200000000]," +
    // above 10G: 500M
    "[10000000000,500000000]";

  /** Curve controlling number of xferred artifacts after which free
   * space will be refetched, as a function of the amount of free
   * index space.  (On a machine with typical crawled AUs, each
   * artifact takes ~860 bytes of index DB space.) */
  public static final String PARAM_DISK_SPACE_ARTIFACTS_CURVE =
    PREFIX + "diskSpaceArtifactsCurve";
  public static final String DEFAULT_DISK_SPACE_ARTIFACTS_CURVE =
    // below 1M: 100
    "[1000000,100]," +
    // 1M-10M: 1K
    "[1000000,1000],[10000000,1000]," +
    // 10M-100M: 10K
    "[10000000,10000],[100000000,10000]," +
    // above 100M0: 100K
    "[100000000,100000]";

  /** Curve controlling the interval at which to check V2's DB size,
   * as a function of the amount of current size */
  public static final String PARAM_DB_SIZE_CHECK_CURVE =
    PREFIX + "dbSizeCheckCurve";
  public static final String DEFAULT_DB_SIZE_CHECK_CURVE =
    // below 1G: 2 sec
    "[1000000000,2s]," +
    // 1G-10G: 10 sec
    "[1000000000,10s],[10000000000,10s]," +
    // above 10G, 30 sec
    "[10000000000,30s]";

  /** The interval at which to fetch disk usage stats from V2, if not
   * triggered by amount of data xferred */
  public static final String PARAM_DISK_SPACE_INTERVAL =
    PREFIX + "diskSpaceInterval";
  public static final long DEFAULT_DISK_SPACE_INTERVAL = 5 * Constants.MINUTE;

  /** If true, exclude from the active task list tasks that have been
   * created and queued but haven't started executing.  With large
   * executor queues there can be 100s of these which pollute the
   * status display.  But they're sometimes useful for diagnostics. */
  public static final String PARAM_EXCLUDE_QUEUED_TASKS =
    PREFIX + "excludeQueuedTasks";
  public static final boolean DEFAULT_EXCLUDE_QUEUED_TASKS = true;


  //////////////////////////////////////////////////////////////////////
  // Constants
  //////////////////////////////////////////////////////////////////////

  /** Flag to getCurrentStatus() to build status string on the fly. */
  private static final String STATUS_RUNNING = "**Running**";
  private static final String STATUS_MIGRATING_DATABASE = "Migrating database content";
  private static final String STATUS_DONE_MIGRATING_DATABASE = "Finished migrating database";
  private static final String STATUS_COPYING_CONFIG = "Copying config files";
  private static final String STATUS_DONE_COPYING_CONFIG = "Finished copying config files";
  private static final String STATUS_COPYING_USER_ACCOUNTS = "Copying user accounts";
  private static final String STATUS_DONE_COPYING_SYSTEM_SETTINGS = "Finished copying system settings";

  /** Minimum V2 version that has all the features needed by this
   * version of the migrator */
  private static final DaemonVersion MIN_V2_REPO_VERSION =
    new DaemonVersion("2.0.90-beta2");

  public static final ThreadLocal<NumberFormat> TH_BIGINT_FMT =
    new ThreadLocal<NumberFormat>() {
      @Override protected NumberFormat initialValue() {
        return NumberFormat.getInstance();
      }};
  public static final ThreadLocal<DecimalFormat> TH_PERCENT_FMT =
    new ThreadLocal<DecimalFormat>() {
      @Override protected DecimalFormat initialValue() {
        return new DecimalFormat("0");
      }};

  //////////////////////////////////////////////////////////////////////
  // Fields
  //////////////////////////////////////////////////////////////////////

  // Set from config and/or request arguments

  /** Clients to use with API status calls, which we don't want to
   *  block for a long time */
  private V2RestClient cfgApiStatusClient;
  private V2RestClient repoApiStatusClient;

  /** V2 Repository Client */
  private V2RestClient repoClient;
  /** V2 Repository Client with very long timeout */
  private V2RestClient repoLongCallClient;

  /** V2 repo REST status api client */
  private org.lockss.laaws.api.rs.StatusApi repoStatusApiClient;

  /** V2 repo REST artifacts api client */
  private StreamingArtifactsApi repoArtifactsApiClient;
  /** V2 repo REST artifacts api client with long timeout */
  private StreamingArtifactsApi repoArtifactsApiLongCallClient;

  /** V2 repo REST aus api client */
  private org.lockss.laaws.api.rs.AusApi repoAusApiClient;
  /** V2 repo REST aus api client with long timeout */
  private org.lockss.laaws.api.rs.AusApi repoAusApiLongCallClient;

  /** V2 repo REST repo api client (info, namespaces, etc.) */
  private org.lockss.laaws.api.rs.RepoApi repoRepoApiClient;

  /** Repository service port */
  private int repoPort;

  /** V2 repo REST access URL */
  private String repoAccessUrl = null;

  /** V2 configuration client (config and state) */
  private V2RestClient configClient;

  /** V2 cfgsvc REST status api client */
  private org.lockss.laaws.api.cfg.StatusApi cfgStatusApiClient;

  /** V2 State api client */
  private org.lockss.laaws.api.cfg.AusApi cfgAusApiClient;

  /** V2 Users API client */
  private org.lockss.laaws.api.cfg.UsersApi cfgUsersApiClient;

  /** V2 Config files api client */
  private org.lockss.laaws.api.cfg.ConfigApi cfgConfigApiClient;

  /** Configuration service port */
  private int cfgPort;

  /** Configuration service UI port */
  private int cfgUiPort;

  /** V2 cfgsvc REST access URL */
  private String cfgAccessUrl = null;

  /** V2 host name */
  private String hostName;

  /** User Agent */
  private String userAgent;

  /** User name used to access v2 service */
  private String userName;

  /** Password used to access v2 service */
  private String userPass;

  /** V2 namespace */
  private String namespace;

  private OpType opType;

  private boolean isPartialContent = false;
  private boolean checkMissingContent = DEFAULT_CHECK_MISSING_CONTENT;

  private boolean isCompareBytes;
  private UseFetchUrl useFetchUrl = DEFAULT_USE_FETCH_URL;
  private UseBulkMode useBulkMode = DEFAULT_USE_BULK_MODE;
  private boolean isShowInstrumentation = DEFAULT_INSTRUMENTATION;
  private long diskSpaceFetchInterval = DEFAULT_DISK_SPACE_INTERVAL;
  private boolean excludeQueuedTasks = DEFAULT_EXCLUDE_QUEUED_TASKS;
  private long interAuDelay = DEFAULT_INTER_AU_DELAY;
  private CompoundLinearSlope diskSpaceXferBytesCurve;
  private CompoundLinearSlope diskSpaceXferArtifactsCurve;
  private CompoundLinearSlope dbSizeCheckIntervalCurve;

  private long nextDiskSpaceFetchTime;  // next time to fetch disk space
  private long nextDiskSpaceFetchBytes; // next byte count to fetch disk space
  private long nextDiskSpaceFetchArtifacts; // next artifact count to fetch disk space
  private String currentDiskSpace;
  private long diskFreeContent;
  private long diskFreeIndex;

  private boolean isGenerateTestErrors;
  private boolean isCompareEvenIfVersionMismatch;

  private boolean includedOnly = V2_DEFAULT_INCLUDED_ONLY;
  private PatternIntMap maxVersionsAuidMap = PatternIntMap.EMPTY;

  // Retries and timeouts
  /** the time to wait for a connection before timing out */
  private long connectTimeout;
  /** the time to wait for read/write before timing out */
  private long readTimeout;
  /** the time to wait for long operations (index) before timing out */
  private long longReadTimeout;
  /** the time to wait for a status API connection before timing out */
  private long statusConnectTimeout;
  /** the time to wait for a status API read/write before timing out */
  private long statusReadTimeout;

  /** Max number of times to retry requests (after retryable failures) */
  private int maxRetryCount;
  /** Delay for initial retry, multipied by retry count for each
   * successive retry. */
  private long retryBackoffDelay;

  // debug support
  private boolean debugRepoReq;
  private boolean debugConfigReq;

  // Thread pool for each activity, each with its own queue.
  private ThreadPoolExecutor copyIterExecutor;
  private ThreadPoolExecutor retryIterExecutor;
  private ThreadPoolExecutor verifyIterExecutor;
  private ThreadPoolExecutor copyExecutor;
  private ThreadPoolExecutor verifyExecutor;
  private ThreadPoolExecutor stateCopyExecutor;
  private ThreadPoolExecutor miscExecutor;
  private ThreadPoolExecutor indexExecutor;
  private long executorRetryInterval;

  //////////////////////////////////////////////////////////////////////
  // State vars
  //////////////////////////////////////////////////////////////////////

  private org.lockss.laaws.model.cfg.ApiStatus cfgStatus;
  private org.lockss.laaws.model.rs.ApiStatus repoStatus;

  /** All AUIDs known to V2 repo at start of execution */
  private final Set<String> v2Aus = new HashSet<>();
  // Primary AU move queue.  Holds AUIDs not AUs to make plugin-reload
  // AU restart less disruptive.  Grouped by plugin key so the scheduler
  // can take per-plugin restart-coordination locks one plugin at a time.
  private final LinkedHashMap<String, LinkedHashSet<String>>
      auMoveQueueByPlugin = new LinkedHashMap<>();

  /** Counts down to zero when all AUs in request are finished */
  private CountUpDownLatch ausLatch;
  /** Filled when request completely done and report written */
  private OneShotSemaphore doneSem = new OneShotSemaphore();

  private boolean failed = false;
  private boolean globalAbort = false;
  private boolean globalStop = false;
  private String abortReason = null;
  private String stopReason = null;

  ConfigManager cfgManager;
  PluginManager pluginManager;
  RepositoryManager repoMgr;
  private final CrawlManager crawlMgr;
  private final PollManager pollMgr;
  private final MetadataManager mdMgr;
  MigrationManager migrationMgr;

  //////////////////////////////////////////////////////////////////////
  // Constructor, config, init
  //////////////////////////////////////////////////////////////////////

  public V2AuMover() {
    LockssDaemon theDaemon = LockssDaemon.getLockssDaemon();
    cfgManager = theDaemon.getConfigManager();
    pluginManager = theDaemon.getPluginManager();
    repoMgr = theDaemon.getRepositoryManager();
    crawlMgr = theDaemon.getCrawlManager();
    pollMgr = theDaemon.getPollManager();
    mdMgr = theDaemon.getMetadataManager();
    migrationMgr = theDaemon.getMigrationManager();
    Configuration config = ConfigManager.getCurrentConfig();
    setInitialConfig(config);
    setConfig(config, null, config.differences(null));
  }

  /**
   * Process one-time config params, which take effect only at the
   * start of a request.
   */
  private void setInitialConfig(Configuration config) {
    userAgent = config.get(V2_PARAM_USER_AGENT, V2_DEFAULT_USER_AGENT);
    namespace = config.get(V2_PARAM_NAMESPACE, V2_DEFAULT_NAMESPACE);
    cfgPort = config.getInt(PARAM_CFG_PORT, DEFAULT_CFG_PORT);
    cfgUiPort = config.getInt(PARAM_CFG_UI_PORT, DEFAULT_CFG_UI_PORT);
    repoPort = config.getInt(PARAM_RS_PORT, DEFAULT_RS_PORT);
    debugRepoReq = config.getBoolean(DEBUG_REPO_REQUEST,
                                     DEFAULT_DEBUG_REPO_REQUEST);
    debugConfigReq = config.getBoolean(DEBUG_CONFIG_REQUEST,
                                       DEFAULT_DEBUG_CONFIG_REQUEST);

    String logdir = config.get(PARAM_REPORT_DIR, DEFAULT_REPORT_DIR);
    String logfile = config.get(PARAM_REPORT_FILE, DEFAULT_REPORT_FILE);
    String errfile = config.get(PARAM_ERROR_REPORT_FILE,
                                DEFAULT_ERROR_REPORT_FILE);
    reportFile = new File(logdir, logfile);
    errorFile = new File(logdir, errfile);
  }

  /**
   * Set or update config params that can be changed on the fly.
   */
  public void setConfig(Configuration config, Configuration oldConfig,
			Configuration.Differences changedKeys) {
    if (changedKeys.contains(PREFIX)) {

      if (changedKeys.contains(V2_PARAM_MAX_VERSIONS_AUID_MAP)) {
	installMaxVersionsMap((List<String>)config
                              .getList(V2_PARAM_MAX_VERSIONS_AUID_MAP,
                                       V2_DEFAULT_MAX_VERSIONS_AUID_MAP));
      }
      includedOnly = config.getBoolean(V2_PARAM_INCLUDED_ONLY,
                                       V2_DEFAULT_INCLUDED_ONLY);

      // XXX timeouts take effect only at request start.  Check
      // whether ok to call V2RestClient.setConnectTimeout(), etc. on
      // the fly - creates a new OkHttpClient
      connectTimeout = config.getTimeInterval(PARAM_CONNECTION_TIMEOUT,
                                              DEFAULT_CONNECTION_TIMEOUT);
      readTimeout = config.getTimeInterval(PARAM_READ_TIMEOUT,
                                           DEFAULT_READ_TIMEOUT);
      longReadTimeout = config.getTimeInterval(PARAM_LONG_READ_TIMEOUT,
                                               DEFAULT_LONG_READ_TIMEOUT);
      statusConnectTimeout = config.getTimeInterval(PARAM_STATUS_CONNECTION_TIMEOUT,
                                              DEFAULT_STATUS_CONNECTION_TIMEOUT);
      statusReadTimeout = config.getTimeInterval(PARAM_STATUS_READ_TIMEOUT,
                                           DEFAULT_STATUS_READ_TIMEOUT);
      dbCopyTimeout = config.getTimeInterval(PARAM_DB_COPY_TIMEOUT,
        DEFAULT_DB_COPY_TIMEOUT);

      maxRetryCount = config.getInt(PARAM_MAX_RETRY_COUNT,
                                    DEFAULT_MAX_RETRY_COUNT);
      retryBackoffDelay = config.getLong(PARAM_RETRY_BACKOFF_DELAY,
                                         DEFAULT_RETRY_BACKOFF_DELAY);
      checkMissingContent = config.getBoolean(PARAM_CHECK_MISSING_CONTENT,
                                              DEFAULT_CHECK_MISSING_CONTENT);

      useFetchUrl = config.getEnumIgnoreCase(UseFetchUrl.class,
                                             PARAM_USE_FETCH_URL,
                                             DEFAULT_USE_FETCH_URL);
      useBulkMode = config.getEnumIgnoreCase(UseBulkMode.class,
                                             PARAM_USE_BULK_MODE,
                                             DEFAULT_USE_BULK_MODE);
      isShowInstrumentation =
        config.getBoolean(PARAM_INSTRUMENTATION, DEFAULT_INSTRUMENTATION);

      isGenerateTestErrors = config.getBoolean(PARAM_GENERATE_TEST_ERRORS,
                                               DEFAULT_GENERATE_TEST_ERRORS);
      isCompareEvenIfVersionMismatch =
        config.getBoolean(PARAM_COMPARE_EVEN_IF_VERSION_MISMATCH,
                          DEFAULT_COMPARE_EVEN_IF_VERSION_MISMATCH);
      copyIterExecutor =
        createOrReConfigureExecutor(copyIterExecutor, config,
                                    PARAM_COPY_ITER_EXECUTOR_SPEC,
                                    DEFAULT_COPY_ITER_EXECUTOR_SPEC);
      retryIterExecutor =
        createOrReConfigureExecutor(retryIterExecutor, config,
                                    PARAM_RETRY_ITER_EXECUTOR_SPEC,
                                    DEFAULT_RETRY_ITER_EXECUTOR_SPEC);
      verifyIterExecutor =
        createOrReConfigureExecutor(verifyIterExecutor, config,
                                    PARAM_VERIFY_ITER_EXECUTOR_SPEC,
                                    DEFAULT_VERIFY_ITER_EXECUTOR_SPEC);
      copyExecutor = createOrReConfigureExecutor(copyExecutor, config,
                                                 PARAM_COPY_EXECUTOR_SPEC,
                                                 DEFAULT_COPY_EXECUTOR_SPEC);
      verifyExecutor = createOrReConfigureExecutor(verifyExecutor, config,
                                                   PARAM_VERIFY_EXECUTOR_SPEC,
                                                   DEFAULT_VERIFY_EXECUTOR_SPEC);
      indexExecutor = createOrReConfigureExecutor(indexExecutor, config,
                                                  PARAM_INDEX_EXECUTOR_SPEC,
                                                  DEFAULT_INDEX_EXECUTOR_SPEC);
      stateCopyExecutor =
        createOrReConfigureExecutor(stateCopyExecutor, config,
                                    PARAM_STATE_COPY_EXECUTOR_SPEC,
                                    DEFAULT_STATE_COPY_EXECUTOR_SPEC);
      miscExecutor = createOrReConfigureExecutor(miscExecutor, config,
                                                 PARAM_MISC_EXECUTOR_SPEC,
                                                 DEFAULT_MISC_EXECUTOR_SPEC);

      executorRetryInterval =
        config.getTimeInterval(PARAM_EXECUTOR_RETRY_INTERVAL,
                               DEFAULT_EXECUTOR_RETRY_INTERVAL);

      if (changedKeys.contains(PARAM_DISK_SPACE_BYTES_CURVE)) {
        String curve = config.get(PARAM_DISK_SPACE_BYTES_CURVE,
                                  DEFAULT_DISK_SPACE_BYTES_CURVE);
        try {
          diskSpaceXferBytesCurve = new CompoundLinearSlope(curve);
        } catch (Exception e) {
          log.warning("Malformed diskSpaceBytesCurve: " + curve, e);
          diskSpaceXferBytesCurve =
            new CompoundLinearSlope(DEFAULT_DISK_SPACE_BYTES_CURVE);
        }
      }
      if (changedKeys.contains(PARAM_DISK_SPACE_ARTIFACTS_CURVE)) {
        String curve = config.get(PARAM_DISK_SPACE_ARTIFACTS_CURVE,
                                  DEFAULT_DISK_SPACE_ARTIFACTS_CURVE);
        try {
          diskSpaceXferArtifactsCurve = new CompoundLinearSlope(curve);
        } catch (Exception e) {
          log.warning("Malformed diskSpaceArtifactsCurve: " + curve, e);
          diskSpaceXferArtifactsCurve =
            new CompoundLinearSlope(DEFAULT_DISK_SPACE_ARTIFACTS_CURVE);
        }
      }
      if (changedKeys.contains(PARAM_DB_SIZE_CHECK_CURVE)) {
        String curve = config.get(PARAM_DB_SIZE_CHECK_CURVE,
                                  DEFAULT_DB_SIZE_CHECK_CURVE);
        try {
          dbSizeCheckIntervalCurve = new CompoundLinearSlope(curve);
        } catch (Exception e) {
          log.warning("Malformed diskSpaceBytesCurve: " + curve, e);
          diskSpaceXferBytesCurve =
            new CompoundLinearSlope(DEFAULT_DB_SIZE_CHECK_CURVE);
        }
      }

      diskSpaceFetchInterval =
        config.getTimeInterval(PARAM_DISK_SPACE_INTERVAL,
                               DEFAULT_DISK_SPACE_INTERVAL);

      excludeQueuedTasks =
        config.getBoolean(PARAM_EXCLUDE_QUEUED_TASKS,
                          DEFAULT_EXCLUDE_QUEUED_TASKS);

      interAuDelay = config.getTimeInterval(PARAM_INTER_AU_DELAY,
                                            DEFAULT_INTER_AU_DELAY);
    }
  }

  /**
   * Set up regex map of auid pattern -> max versions per CU to copy
   *
   * @param patternPairs A List<String> with the patterns.
   */
  private void installMaxVersionsMap(List<String> patternPairs) {
    if (patternPairs == null) {
      log.debug("Installing empty max versions map");
      maxVersionsAuidMap = PatternIntMap.EMPTY;
    } else {
      try {
        maxVersionsAuidMap = new PatternIntMap(patternPairs);
	log.debug("Installed max versions map: " + maxVersionsAuidMap);
      } catch (IllegalArgumentException e) {
	log.error("Illegal max versions map, ignoring", e);
	log.error("Max versions map unchanged: " + maxVersionsAuidMap);
      }
    }
  }


  /** Set up to execute a sequence of migration operations.  Create
   * REST clients, open reports files */
  void initBatch(Args args) {
    hostName = args.host;
    userName = args.uname;
    userPass = args.upass;

    if (StringUtil.isNullString(hostName)) {
      String msg = "Destination hostname must be supplied.";
      totalCounters.addError(msg);
      throw new IllegalArgumentException(msg);
    }
    if (userName == null || userPass == null) {
      String msg = "Missing user name or password.";
      totalCounters.addError(msg);
      throw new IllegalArgumentException(msg);
    }

    try {
      cfgAccessUrl = new URL("http", hostName, cfgPort, "").toString();
      if (cfgAccessUrl == null || UrlUtil.isMalformedUrl(cfgAccessUrl)) {
        totalCounters.addError("Missing or invalid configuration service url: " + cfgAccessUrl);
        throw new IllegalArgumentException(
            "Missing or invalid configuration service url: " + cfgAccessUrl);
      }
      // Rest client for short-timeout API status calls
      cfgApiStatusClient = makeV2RestClient();
      setTimeouts(cfgApiStatusClient, "status", statusConnectTimeout,
          statusReadTimeout);
      setClientParams(cfgApiStatusClient, userName, userPass, userAgent,
          cfgAccessUrl, debugRepoReq);

      configClient = makeV2RestClient();
      setTimeouts(configClient, "config", connectTimeout, readTimeout);
      setClientParams(configClient, userName, userPass, userAgent,
          cfgAccessUrl, debugRepoReq);
      // Assign the client to the status api and aus api
      cfgStatusApiClient = new org.lockss.laaws.api.cfg.StatusApi(cfgApiStatusClient);
      cfgAusApiClient = new org.lockss.laaws.api.cfg.AusApi(configClient);
      cfgUsersApiClient = new org.lockss.laaws.api.cfg.UsersApi(configClient);
      cfgConfigApiClient = new org.lockss.laaws.api.cfg.ConfigApi(configClient);
    }
    catch (MalformedURLException mue) {
      totalCounters.addError("Error parsing REST Configuration Service URL: "
          + mue.getMessage());
      throw new IllegalArgumentException(
          "Missing or invalid configuration service hostName: " + hostName + " port: " + cfgPort);
    }

    try {
      repoAccessUrl = new URL("http", hostName, repoPort, "").toString();
      if (repoAccessUrl == null || UrlUtil.isMalformedUrl(repoAccessUrl)) {
        totalCounters.addError("Missing or invalid repository service url: " + repoAccessUrl);
        throw new IllegalArgumentException(
            "Missing or invalid configuration service url: " + repoAccessUrl);
      }
      // Create a new RepoClient
      repoClient = makeV2RestClient();
//       setTimeouts(repoClient, "repo", connectTimeout, readTimeout);
      setTimeouts(repoClient, "repo", connectTimeout, longReadTimeout);
      repoLongCallClient = makeV2RestClient(repoClient);
      setTimeouts(repoLongCallClient, "index", connectTimeout, longReadTimeout);
      setClientParams(repoClient, userName, userPass, userAgent,
          repoAccessUrl, debugRepoReq);
      setClientParams(repoLongCallClient, userName, userPass, userAgent,
          repoAccessUrl, debugRepoReq);

      // Rest client for short-timeout API status calls
      repoApiStatusClient = makeV2RestClient();
      setTimeouts(repoApiStatusClient, "status", statusConnectTimeout,
          statusReadTimeout);
      setClientParams(repoApiStatusClient, userName, userPass, userAgent,
          repoAccessUrl, debugRepoReq);

      repoStatusApiClient =
          new org.lockss.laaws.api.rs.StatusApi(repoApiStatusClient);
      repoArtifactsApiClient = new StreamingArtifactsApi(repoClient);
      repoArtifactsApiLongCallClient = new StreamingArtifactsApi(repoLongCallClient);
      repoAusApiClient = new org.lockss.laaws.api.rs.AusApi(repoClient);
      repoAusApiLongCallClient = new org.lockss.laaws.api.rs.AusApi(repoLongCallClient);
      repoRepoApiClient = new org.lockss.laaws.api.rs.RepoApi(repoClient);
    }
    catch (MalformedURLException mue) {
      totalCounters.addError("Error parsing REST Configuration Service URL: " + mue.getMessage());
      throw new IllegalArgumentException(
          "Missing or invalid configuration service hostName: " + hostName + " port: " + repoPort);
    }
  }

  /**
   * @param args the arguments for this request.
   * @throws IllegalArgumentException
   */
  void initAuRequest(Args args, String whichAus)
      throws IllegalArgumentException {
    initRequest(args);
    this.whichAus = whichAus;
    isCompareBytes = args.isCompareContent;
    // Must be called after config & args are processed
    initPhaseMap();
    if (whichAus != null) {
      logReport("Selected: " + whichAus);
    }
    if (args.skippedAuids != null && !args.skippedAuids.isEmpty()) {
      logReport("AUIDs requested but not found, skipped: " + args.skippedAuids);
    }
  }

  void initRequest(Args args) throws IllegalArgumentException {
    running = true;
    hasBeenStarted = true;
    opType = args.opType;
    startTime = now();
  }

  V2RestClient makeV2RestClient() {
    return makeV2RestClient(null);
  }

  V2RestClient makeV2RestClient(V2RestClient derivedFromClient) {
    V2RestClient res;
    if (derivedFromClient == null) {
      res = new V2RestClient();
    } else {
      res = new V2RestClient(derivedFromClient.getHttpClient());
    }
    res.setTempFolderPath(PlatformUtil.getSystemTempDir());
    return res;
  }

  V2RestClient setTimeouts(V2RestClient client, String name,
                           long connectTimeout, long dataTimeout) {
    log.debug2("setTimeouts("+ name +"): connect = " +
               StringUtil.timeIntervalToString(connectTimeout) + ", data = " +
               StringUtil.timeIntervalToString(dataTimeout));
    client.setConnectTimeout((int)connectTimeout);
    client.setReadTimeout((int)dataTimeout);
    client.setWriteTimeout((int)dataTimeout);
    return client;
  }

  private void setClientParams(V2RestClient client, String userName,
                               String userPass, String userAgent,
                               String accessUrl, boolean debugReq) {
    client.setUsername(userName);
    client.setPassword(userPass);
    client.setUserAgent(userAgent);
    client.setBasePath(accessUrl);
    client.setDebugging(debugReq);
    client.addInterceptor(new RetryErrorInterceptor());
  }

  //////////////////////////////////////////////////////////////////////
  // Public entry point and top level control
  //////////////////////////////////////////////////////////////////////

  public void executeRequests(List<Args> argsLst)
      throws MigrationTaskFailedException {
    finalStatus = null;
    if (argsLst.size() > 1) {
      log.debug(argsLst.size() +
                " operations requested, using client configuration from the first");
    }
    Args firstArgs = argsLst.get(0);
    initBatch(firstArgs);
    currentStatus = "Checking V2 services";

    try {
      checkV2ServicesAvailable(); // must be called before openReportFiles()
    } catch (IOException e) {
      openReportFiles(firstArgs);
      String msg = "Aborted - couldn't read V2 API status";
      currentStatus = msg + ": " + e.getMessage();;
      setFailed(true);
      log.error(msg, e);
      logReportAndError(msg);
    }
    try {
      openReportFiles(firstArgs);
      DaemonVersion v2RepoVer = new DaemonVersion(getRepoSvcVersion());
      if (v2RepoVer.compareTo(MIN_V2_REPO_VERSION) < 0) {
        currentStatus = "Failed - target is running version " + v2RepoVer +
          ", version " + MIN_V2_REPO_VERSION + " or higher is required.";
        setFailed(true);
      }
      else if (!isDryRun() &&
          !migrationMgr.isTargetInMigrationMode(hostName, cfgUiPort,
                                                userName, userPass)) {
        currentStatus = "Failed - target is not in migration mode";
        setFailed(true);
      } else {
        migrationMgr.setInMigrationMode(true);
        for (Args args : argsLst) {
          try {
            executeRequest(args);
          } catch (Exception e) {
            log.error("executeRequest(" + args + ") threw", e);
            break;
          }
        }
      }
    } catch (IOException e) {
      openReportFiles(firstArgs);
      String msg = "Aborted - couldn't read V2 config";
      currentStatus = msg + ": " + e.getMessage();;
      setFailed(true);
      log.error(msg, e);
      logReportAndError(msg);
    } finally {
      processAuTxtJournal();
      fetchDiskSpace();
      running = false;
      buildFinalStatus();
      closeReports();
      try {
        copyReportsToTarget();
      } catch (Exception e) {
        log.error("Failed to copy migration reports to target", e);
      }
    }
  }

  /** Entry point from MigrateContent servlet.  Synchronous - doesn't
   * return until all AUs in request have been copied. */
  public void executeRequest(Args args) throws MigrationTaskFailedException {
    logReportPhase(opHeader(args));

    try {
      switch (args.opType) {
      case CopySystemSettings:
        moveSystemSettings(args);
        break;
      case CopyDatabase:
        try {
          moveDatabase(args);
        } catch (Exception e) {
          log.error("Copy Database failed, aborting", e);
          throw e;
        }
        break;
      case CopyConfig:
        moveConfigFiles(args);
        break;
      case CopyOnly:
      case CopyAndVerify:
      case VerifyOnly:
        if (args.au != null) {
          // If an AU was supplied, copy it
          moveOneAu(args);
        } else if (args.aus != null) {
          // If a list of AUs was supplied, copy them
          moveAus(args);
        } else if (args.plugins != null) {
          // If a plugin was supplied, copy its AUs
          movePluginAus(args);
        } else {
          // else copy all AUs (that match sel pattern)
          moveAllAus(args);
        }
        waitUntilDone();
        break;
      default:
        log.error("Unknown OpType: " + args.opType + ", ignored");
      }
    } catch (IOException e) {
      log.error("Unexpected exception", e);
      currentStatus = e.getMessage();
    }
  }

  public void abortCopy(String reason) {
    log.info("Abort requested: " + reason);
    abortReason = reason;
    globalAbort = true;
  }

  public void stopCopy(String reason) {
    log.info("Stop requested: " + reason);
    stopReason = reason;
    globalStop = true;
  }

  private void waitUntilDone() {
    try {
      // Wait until last AU finishes
      ausLatch.await();
      // Then a while more for complete completion
      doneSem.waitFull(Deadline.in(10000));
    } catch (InterruptedException e) {
      log.warning("waitUntilDone interrupted" + e);
    }
  }

  /**
   * Move one AU.
   *
   * @param args arg block holding all request args
   * @throws IOException if unable to connect to services or other error
   */
  public void moveOneAu(Args args) throws IOException {
    if (args.au == null) {
      throw new IllegalArgumentException("No AU supplied");
    }
    if (pluginManager.isInternalAu(args.au)) {
      throw new IllegalArgumentException("Can't move internal AUs");
    }
    startTotalTimers();
    initAuRequest(args, ("AU: " + args.au.getName()));
    // get the aus known to the v2 repository
    getV2Aus();
    addToAuMoveQueue(args.au);
    moveQueuedAus();
  }

  /**
   * Move all AUs that match the select patterns.
   *
   * @param args arg block holding all request args
   * @throws IOException if unable to connect to services or other error
   */
  public void moveAllAus(Args args) throws IOException {
    startTotalTimers();
    initAuRequest(args, "All AUs");
    // get the aus known to the v2 repo
    getV2Aus();
    // get the local AUs to move
    for (ArchivalUnit au : pluginManager.getAllAus()) {
      // Don't copy plugin registry AUs
      if (pluginManager.isInternalAu(au)) {
        continue;
      }
      // Filter by selection pattern if set
      if (args.selPatterns != null && !args.selPatterns.isEmpty() &&
          !isMatch(au.getAuId(), args.selPatterns)) {
        continue;
      }
      if (isSkipFinished(args, au)) {
        continue;
      }
      addToAuMoveQueue(au);
    }
    moveQueuedAus();
  }

  /**
   * Move all AUs that match the select patterns.
   *
   * @param args arg block holding all request args
   * @throws IOException if unable to connect to services or other error
   */
  public void movePluginAus(Args args) throws IOException {
    startTotalTimers();
    initAuRequest(args,
                "AUs in plugin(s): " +
                StringUtil.separatedString(args.plugins.stream()
                                           .map(x -> x.getPluginName())
                                           .collect(Collectors.toList())));
    // get the aus known to the v2 repo
    getV2Aus();
    // get the local AUs to move
    args.plugins.stream()
      .flatMap(plug -> StreamSupport.stream(plug.getAllAus().spliterator(),
                                            false))
      // Don't copy internal AUs (test probably unnecessary here)
      .filter(au -> !pluginManager.isInternalAu(au))
      .filter(au -> !isSkipFinished(args, au))
      .forEach(au -> addToAuMoveQueue(au));

    moveQueuedAus();
  }

  private void addToAuMoveQueue(ArchivalUnit au) {
    String auid = au.getAuId();
    String pkey = PluginManager.pluginKeyFromId(
                    PluginManager.pluginIdFromAuId(auid));
    auMoveQueueByPlugin.computeIfAbsent(pkey, k -> new LinkedHashSet<>())
                       .add(auid);
  }

  /** Move all AUs specified by uploaded AUIDs file */
  public void moveAus(Args args) throws IOException {
    startTotalTimers();
    for (ArchivalUnit au : args.aus) {
      addToAuMoveQueue(au);
    }
    initAuRequest(args, "AUIDs from file: " + args.auidsFilename);
    // get the aus known to the v2 repo
    getV2Aus();
    moveQueuedAus();
  }

  private boolean isSkipFinished(Args args, ArchivalUnit au) {
    if (!args.isSkipFinished) return false;
    AuState auState = AuUtil.getAuState(au);
    switch (auState.getMigrationState()) {
    case Finished: return true;
    default: return false;
    }
  }

  void startTotalTimers() {
    totalTimers.start(Phase.TOTAL);
    totalTimers.start(Phase.COPY);
    totalTimers.start(Phase.VERIFY);
  }

  /** Start/enqueue all AUs in auMoveQueueByPlugin */
  private void moveQueuedAus() throws IOException {
    ausLatch = new CountUpDownLatch(1, "AU");
    currentStatus = STATUS_RUNNING;
    totalAusToMove = auMoveQueueByPlugin.values().stream()
        .mapToInt(Set::size).sum();
    String msg = "Processing " + StringUtil.numberOfUnits(totalAusToMove, "AU");
    log.debug(msg);
    logReport(msg + "\n");

    // Schedule batches per plugin, taking the per-plugin restart-coord
    // lock first so that all AUs of one plugin migrate as a group while
    // a plugin reload is held off.  Use tryGetLock to avoid blocking on
    // any one plugin and prefer making progress on whichever plugins are
    // currently free.
    List<Map.Entry<String, LinkedHashSet<String>>> remaining =
        new ArrayList<>(auMoveQueueByPlugin.entrySet());
    int restartAttempts = 0;
    while (!remaining.isEmpty() && !isAbort() && !isStop()) {
      boolean processedSome = false;
      for (Iterator<Map.Entry<String, LinkedHashSet<String>>> it =
               remaining.iterator(); it.hasNext(); ) {
        Map.Entry<String, LinkedHashSet<String>> e = it.next();
        SemaphoreMap<String>.SemaphoreLock lock =
            pluginManager.getPluginRestartCoordLocks().tryGetLock(e.getKey());
        if (lock != null) {
          waitingMsg = null;
          if (restartAttempts > 0) {
            log.info("Got plugin lock for: " + PluginManager.pluginNameFromKey(e.getKey()));
          }
          scheduleMigrationBatch(e.getKey(), e.getValue(), lock);
          it.remove();
          processedSome = true;
        }
      }
      // Pause then retry to get remaining locks
      if (!processedSome && !remaining.isEmpty() && !isAbort()) {
        waitingMsg = "Waiting for plugin reloading to complete";
        if (restartAttempts++ % 1000 == 0) {
          List<String> waitingForPlugins = remaining.stream()
              .map((ent) -> PluginManager.pluginNameFromKey(ent.getKey()))
              .collect(Collectors.toList());
          log.info("Waiting for plugins locked by PluginManager: " + waitingForPlugins);
        }
        try { Thread.sleep(10_000); }
        catch (InterruptedException ie) {
          Thread.currentThread().interrupt(); break;
        }
      }
    }
    ausLatch.countDown();
    enqueueFinishAll();
  }

  /**
   * Schedule all AUs in one per-plugin batch.  The supplied lock is
   * wrapped in a {@link BatchLockToken} whose ref-count starts at 1
   * (the scheduler's own ref).  Each scheduled AU bumps the count, and
   * the corresponding {@code Action.FinishAu} drops it.  After
   * scheduling all AUs we release the scheduler's ref so the lock is
   * freed when the last AU finishes (or immediately if none were
   * scheduled).
   */
  private void scheduleMigrationBatch(String pkey, Set<String> auids,
      SemaphoreMap<String>.SemaphoreLock lock) {
    BatchLockToken token = new BatchLockToken(pkey, lock);
    try {
      for (String auid : auids) {
        // If stop or abort requested, skip remaining AUs in this batch
        if (isAbort() || isStop()) {
          break;
        }
        ArchivalUnit au = pluginManager.getAuFromId(auid);
        if (au == null) {
          log.warning("AU has been deleted/deactivated: " + auid);
          continue;
        }
        moveAu(au, token);
      }
    } finally {
      // Drop the scheduler's self-ref.  If no AUs were scheduled this
      // also releases the underlying lock immediately.
      token.decrement();
    }
  }

  public boolean isDryRun() {
    return migrationMgr.isDryRun();
  }

  private void setAuMigrationState(ArchivalUnit au,
                                   AuState.MigrationState state,
                                   AuStatus auStat) {
    // Do nothing if dry run mode
    if (isDryRun()) {
      return;
    }

    AuState auState = AuUtil.getAuState(au);

    if (auState.getMigrationState() == state) {
      log.warning("AU migration state is already " + state);
      return;
    }

    auState.setMigrationState(state);

    switch (state) {
      case Aborted:
        // Migration state is checked when determining crawling and polling
        // eligibility; nothing further to do to signal those activities can
        // be resumed.
        break;
      case InProgress:
        crawlMgr.abortAuCrawls(au);
        pollMgr.cancelAuPolls(au);
        if (mdMgr != null) {
          mdMgr.abortAuIndexing(au);
        }
        break;
      case Finished:
        // Optionally delete the AU from the system
        if (opType.isCopy() && !isDryRun()) {
          try {
            if (migrationMgr.isDeleteMigratedAus()) {
              if (auHasErrors(auStat)) {
                log.warning("AU has errors, deactivating instead of deleting: "
                            + au.getName());
                pluginManager.deactivateAuForMigration(au);
              } else {
                pluginManager.deleteAuForMigration(au);
              }
            } else {
              if (auHasErrors(auStat)) {
                log.warning("AU has errors, deactivating anyway: "
                            + au.getName());
              }
              pluginManager.deactivateAuForMigration(au);
            }
          } catch (IOException e) {
            throw new RuntimeException(e);
          }
        }
    }
  }

  private boolean auHasErrors(AuStatus auStat) {
    Counters ctrs = auStat.getCounters();
    return ctrs.getVal(CounterType.URLS_FAILED_COPY) != 0 ||
      ctrs.getVal(CounterType.URLS_FAILED_VERIFY) != 0;
  }

  private void processAuTxtJournal() {
    try {
      if (pluginManager.processAuTxtJournal()) {
        cfgManager.reloadAndWait();
      }
    } catch (IOException e) {
      log.error("Failed to process AU config journal", e);
      addError("Failed to process AU config journal: " + e);
    }
  }

  private String auErrorsDetail(AuStatus auStat) {
    if (!auHasErrors(auStat)) {
      return null;
    }
    Counters ctrs = auStat.getCounters();
    StringBuilder sb = new StringBuilder();
    long cUrls = ctrs.getVal(CounterType.URLS_FAILED_COPY);
    long vUrls = ctrs.getVal(CounterType.URLS_FAILED_VERIFY);
    long cArts = ctrs.getVal(CounterType.ARTIFACTS_FAILED_COPY);
    long vArts = ctrs.getVal(CounterType.ARTIFACTS_FAILED_VERIFY);
    if (cUrls > 0 || vArts > 0) {
      sb.append(auStat.getAuName());
      sb.append(": ");
      List<String> lst = new ArrayList<>();
      if (cUrls > 0) {
        lst.add(String.format("%s of %s failed copy",
                              StringUtil.numberOfUnits(cArts, "version"),
                              StringUtil.numberOfUnits(cUrls, "URL")));
      }
      if (vUrls > 0) {
        lst.add(String.format("%s of %s failed verify",
                              StringUtil.numberOfUnits(vArts, "version"),
                              StringUtil.numberOfUnits(vUrls, "URL")));
      }
      StringUtil.separatedString(lst, "", ", ", "", sb);
    }
    return sb.toString();
  }

  private void moveDatabase(Args args) throws MigrationTaskFailedException {
    currentStatus = STATUS_MIGRATING_DATABASE;

    initRequest(args);

    // Migrate the database
    MigrationTask task  = MigrationTask.migrateDb(this);
    DBMover dbMover = new DBMover(this, task);

    dbMover.run();

    currentStatus = STATUS_DONE_MIGRATING_DATABASE;
    logReport(currentStatus);
  }

  private void moveSystemSettings(Args args) {
    initRequest(args);

    // Move user accounts
    currentStatus = STATUS_COPYING_USER_ACCOUNTS;
    MigrationTask task = MigrationTask.copyUserAccounts(this);
    UserAccountMover userAcctMover = new UserAccountMover(this, task);
    if (!userAcctMover.getAccountsToMove().isEmpty()) {
      userAcctMover.run();
      currentStatus = STATUS_DONE_COPYING_SYSTEM_SETTINGS;
      logReport("Copied user accounts");
    } else {
    }
  }

  private void moveConfigFiles(Args args) throws MigrationTaskFailedException {
    currentStatus = STATUS_COPYING_CONFIG;

    initRequest(args);

    // Migrate the database
    MigrationTask task  = MigrationTask.migrateConfigFiles(this);
    ConfigFileMover cfMover = new ConfigFileMover(this, task);

    cfMover.run();

    currentStatus = STATUS_DONE_COPYING_CONFIG;
    logReport(currentStatus);
  }

//   public Configuration buildV2MigrateConfig() {
//     Configuration v1Config = cfgManager.getCurrentConfig();
//     Configuration v2MigConfig = ConfigManager.newConfiguration();

// //     v2MigConfig.put(V2_PARAM_IS_IN_MIGRATION_MODE, "true");
// //     v2MigConfig.put(V2_PARAM_SUBSCRIPTION_DEFERRED, "true");
// //     v2MigConfig.put(V2_PARAM_LCAP_MIGRATE_FROM, migrationMgr.getMigrateFromId())

// //     String v1Id = v1Config.get(IdentityManager.PARAM_LOCAL_V3_IDENTITY);
// //     v2MigConfig.put(V2_PARAM_LCAP_MIGRATE_FROM, migrationMgr.getMigrateFromId())
//     return v2MigConfig;
//   }

// //   private void deleteV2MigrateConfig() {
// //     ConfigFileMover cfMover = new ConfigFileMover(this, task);
// //     try {
// //       Configuration v2EmptyMigConfig = ConfigManager.newConfiguration();
// //       cfMover.writeV2ConfigFile(SECTION_NAME_MIGRATION, v2EmptyMigConfig,
// //                                 "Enable V2 migration behavior during migration from V1");
// //     } catch (ApiException | IOException e) {
// //       String msg = "Couldn't set migration params in V2";
// //       log.error(msg, e);
// //       auMover.logReportAndError(msg + ": " + e);
// //     }
// //   }

  /**
   * Start the state machine for an AU, attaching the per-plugin batch
   * lock token so the lock survives until the AU's FinishAu action.
   */
  protected void moveAu(ArchivalUnit au, BatchLockToken token) {
    log.debug2("Starting " + au.getName());
    interAuDelay();
    token.increment();
    ausLatch.countUp();
    AuStatus auStat = new AuStatus(this, au);
    auStat.setBatchToken(token);
    auStat.getCounters().setParent(totalCounters);
    String auName = au.getName();
    log.debug("Starting state machine for AU: " + auName);

    setAuMigrationState(au, AuState.MigrationState.InProgress, auStat);
    auStat.setPhase(Phase.QUEUE);       // For display purposes only,
                                        // unlikely to be seen.
    switch (opType) {
    case VerifyOnly:
      try {
        addActiveAu(au, auStat);
        enterPhase(auStat, Phase.VERIFY);
      } catch (Exception ex) {
        log.error("Unexpected exception starting AU verify", ex);
        updateReport(auStat);
        String err = String.format("Failed to start AU verify phase (%s): %s",
                                   ex.toString(), auName);
        auStat.addError(err);
        addAuError(err);
        setFailed(true);
      }
      break;
    case CopyOnly:
    case CopyAndVerify:
      if (existsInV2(au)) {
        if (!checkMissingContent) {
          log.debug2("V2 Repo already has au " + au.getName() + ", skipping.");
          totalAusSkipped++;
          enterPhase(auStat, Phase.FINISH);
          return;
        } else {
          log.debug2("V2 Repo already has au " + au.getName() + ", enqueueing anyway to check for uncopied content.");
        }
      }

      try {
        addActiveAu(au, auStat);
        log.debug("Enqueueing: " + auName);
        // Bulk mode works correctly only if the AU is completely absent
        // from the V2 repo
        if (useBulkMode(au)) {
          // Might be better to delay startBulk() until first copy task runs
          try {
            startBulk(namespace, auStat.getAuId());
            auStat.setIsBulk(true); // remember to finishBulk for this AU
          } catch (UnsupportedOperationException e) {
            // Expected if not running against a V2 repo configured to
            // use DispatchingArtifactIndex wrapping a Volatile &
            // normal index
            log.debug2("startBulk() not supported, continuing.");
          }
        }
        // Start the process.  Enqueues the CuMover tasks.
        enterPhase(auStat, Phase.COPY);

      } catch (Exception ex) {
        log.error("Unexpect exception starting AU copy", ex);
        updateReport(auStat);
        String err = String.format("Failed to start AU copy phase (%s): %s",
                                   ex.toString(), auName);
        auStat.addError(err);
        addAuError(err);
        setFailed(true);
      }
      break;
    }
  }

  // Inject artificial delay for testing
  void interAuDelay() {
    if (interAuDelay > 0) {
      log.debug("Pausing for " + StringUtil.timeIntervalToString(interAuDelay));
      try { Thread.sleep(interAuDelay); }
      catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      }
    }
  }

  boolean useBulkMode(ArchivalUnit au) {
    if (existsInV2(au)) {
      return false;
    }
    switch (useBulkMode) {
    case NEVER: return false;
    case ALWAYS: return true;
    case NON_SOURCE: return !au.isBulkContent();
    default: return false;
    }
  }

  //////////////////////////////////////////////////////////////////////
  // State machine
  //////////////////////////////////////////////////////////////////////

  /*
   * Ad hoc state machine to drive AU through migration phases.
   * (States are called Phases for historical reasons and because
   * "State" has lots of other uses here.)  Phases optionally specify
   * an entry action, and pool/queue in which to run that action, and
   * a next phase.
   *
   * Most entry actions enqueue one or more Phase-specific
   * MigrationTasks, which run in a thread pool.  These phases
   * maintain a CountUpDownLatch, incremented as work is added to the
   * pool queue, decremented as work is completed.  When the latch
   * counts down to zero, all the work for the phase is done, and
   * exitPhase is called (from the latch's runAtZero hook).
   *
   * The phase transition actions are implemented in a switch below.
   *
   */

  // Phases are defined in reverse order to avoid illegal forward references
  enum Phase {
    QUEUE("Queued"),                    // First phase
    START("Starting"),
    COPY("Copying", "Examined"),
    RETRY("Retrying failed copies", "Retried"),
    INDEX("Indexing"),
    VERIFY("Checking", "Checked"),
    COPY_STATE("Processing State", "Processed"),
    FINISH("Finishing"),
    DONE(""),                           // Last phase
    ABORT("Aborted"),

    TOTAL("Total");    // not really a phase, used for aggregate stats

    private String gerund;
    private String pastPart;

    Phase(String gerund) {
      this(gerund, null);
    }

    Phase(String gerund, String pastPart) {
      this.gerund = gerund;
      this.pastPart = pastPart;
    }

    public String toString() {
      return gerund;
    }

    public String gerund() {
      return gerund;
    }

    public String pastPart() {
      return pastPart;
    }

    public String verb() {
      return gerund.replaceAll("ing", "");
    }
  }

  Map<Phase,PD> pdMap;

  Phase firstStatePhase() {
    return Phase.COPY_STATE;
  }

  void initPhaseMap() {
    pdMap =
      MapUtil.
      map(
//           Phase.COPY, new PD(Action.EnqCopy, copyIterExecutor, Phase.INDEX),
          Phase.COPY, new PD(Action.EnqCopy, copyIterExecutor, Phase.RETRY),
          Phase.RETRY, new PD(Action.EnqRetry, retryIterExecutor, Phase.INDEX),
          Phase.INDEX, new PD(Action.EnqIndex, null,
                              opType.isVerify() ? Phase.VERIFY : firstStatePhase()),
          Phase.VERIFY, new PD(Action.EnqVerify, verifyIterExecutor,
                               firstStatePhase()),
          Phase.COPY_STATE, new PD(Action.EnqCopyState, null, Phase.FINISH),
          Phase.FINISH, new PD(Action.FinishAu, null, Phase.DONE)
          );
  }

  class PD {
    private Action enterAction;
    private ThreadPoolExecutor enterExecutor;
    private Phase next;

    PD(Phase next) {
      this(null, null, next);
    }

    PD(Action enterAction, ThreadPoolExecutor enterExecutor, Phase next) {
      this.enterAction = enterAction;
      this.enterExecutor = enterExecutor;
      this.next = next;
    }

    public Action getEnterAction() {
      return enterAction;
    }

    public ThreadPoolExecutor getEnterExecutor() {
      return enterExecutor;
    }

    public Phase getNextPhase() {
      return next;
    }

    public String toString() {
      return "[PD]";
    }
  }

  private final PD NULL_PD = new PD(null, null, null);

  PD getPD(Phase phase) {
    PD res = pdMap.get(phase);
    return res != null ? res : NULL_PD;
  }

  Action getEnterAction(Phase phase) {
    return getPD(phase).getEnterAction();
  }

  ThreadPoolExecutor getEnterExecutor(Phase phase) {
    return getPD(phase).getEnterExecutor();
  }

  Phase getNextPhase(Phase phase) {
    return getPD(phase).getNextPhase();
  }

  /** Enter a phase and run or enqueue the enterAction if any */
  void enterPhase(AuStatus auStat, Phase phase) {
    if (getEnterExecutor(phase) != null) {
      log.debug2("enqueueEnterPhase("+phase+")");
      getEnterExecutor(phase).execute(() -> {
          try {
            doEnterPhase(auStat, phase);
          } catch (Exception | OutOfMemoryError e) {
            auStat.abortAu();
            log.error("Exception entering phase " + phase +
                      " for " + auStat.getAuName(), e);
            auStat.addError("Failed entering phase " + phase +
                            ": " + e.toString());
            // Ensure the AU doesn't get stuck -- advance to FINISH/ABORT
            try {
              auStat.abortAu();
              enterPhase(auStat, Phase.FINISH);
            } catch (Exception e2) {
              log.error("Failed to abort AU after phase entry failure", e2);
              ausLatch.countDown(); // last resort: unblock the global latch
            }
          }
        });
    } else {
      doEnterPhase(auStat, phase);
    }
  }

  /** Enter the phase and run its enterAction. */
  void doEnterPhase(AuStatus auStat, Phase phase) {
    log.debug2("enterPhase("+phase+")");
    auStat.setPhase(phase);
    Action action = getEnterAction(phase);
    if (action != null) {
      doAction(auStat, action);
    }
  }

  /** Exit the current phase, enter the next if one is specified */
  void exitPhase(AuStatus auStat) {
    Phase phase = auStat.getPhase();
    log.debug2("exitPhase("+phase+")");
    if (phase == null) {
      return;
    }
    if (auStat.hasStarted(phase)) {
      auStat.stop(phase);
    }
    Phase next = getNextPhase(phase);
    if (next != null) {
      enterPhase(auStat, next);
    }
  }

  //////////////////////////////////////////////////////////////////////
  // State transition actions
  //////////////////////////////////////////////////////////////////////

  enum Action {
    EnqCopy, EnqRetry, EnqVerify,
    EnqCopyState,
    EnqIndex, FinishAu
  }

  void doAction(AuStatus auStat, Action action) {
    ArchivalUnit au = auStat.getAu();
    String auName = auStat.getAuName();
    switch (action) {
    case EnqCopy:
      log.debug2("Enqueueing copy AU: " + auName);
      enqueueCopyAuContent(auStat);
      break;
    case EnqRetry:
      log.debug2("Enqueueing copy AU retries: " + auName);
      enqueueRetryCopyAuContent(auStat);
      break;
    case EnqVerify:
      if (opType.isVerify()) {
        log.debug2("Enqueueing AU verify: " + auName);
        enqueueVerifyAuContent(auStat);
      } else {
        log.debug2("Skipping verify: " + auName);
        exitPhase(auStat);
      }
      break;
    case EnqCopyState:
      log.debug2("Enqueueing AU state processing: " + auName);
      enqueueTask(MigrationTask.copyAuState(this, au), auStat, stateCopyExecutor);
      break;
    case EnqIndex:
      if (auStat.isBulk()) {
        log.debug2("Enqueueing index AU: " + auName);
        enqueueTask(MigrationTask.finishAuBulk(this, auStat.getAu()), auStat, indexExecutor);
      } else {
        exitPhase(auStat);
      }
      break;
    case FinishAu:
      log.debug2("Finishing AU: " + auName);
      removeActiveAu(au);
      BatchLockToken bt = auStat.getBatchToken();
      updateReport(auStat);
      if (!auStat.hasV1Content()) {
        totalAusEmpty++;
      }
      // Hold the batch's plugin coord lock until the AU has been deactivated,
      // so a plugin reload can't restart it.  The lock must be dropped even
      // if setAuMigrationState() throws.
      try {
        if (auStat.isAbort()) {
          setAuMigrationState(au, AuState.MigrationState.Aborted, auStat);
          enterPhase(auStat, Phase.ABORT);
        } else {
          setAuMigrationState(au, AuState.MigrationState.Finished, auStat);
          totalAusMoved++;
          if (auHasErrors(auStat)) {
            addAuError(auErrorsDetail(auStat));
          }
          if (checkMissingContent && existsInV2(auStat.getAuId())) {
            Counters ctrs = auStat.getCounters();
            if (ctrs != null) {
              if (ctrs.isNonZero(CounterType.ARTIFACTS_MOVED)) {
                totalAusPartiallyMoved++;
              } else {
                totalAusSkipped++;
              }
            }
          }
          auStat.endPhase();
        }
      } finally {
        if (bt != null) bt.decrement();
      }
      addFinishedAu(au, auStat);
      ausLatch.countDown();
      break;
    }
  }

  //////////////////////////////////////////////////////////////////////
  // MigrationTask logic run in thread pools
  //////////////////////////////////////////////////////////////////////

  /**
   * Runnable handed to pool executor
   */
  public class TaskRunner extends LockssRunnable {
    MigrationTask task;
    V2AuMover v2Mover;

    public TaskRunner(V2AuMover v2Mover, MigrationTask task) {
      super("V2AuMover");
      this.v2Mover = v2Mover;
      this.task = task;
    }

    public void lockssRun() {
      setThreadName("V2AuMover: " + task.getType().toString());
      AuStatus auStat = task.getAuStatus();
      if (auStat != null) {
        log.debug3("Running " + task.getType() + " for " + auStat.getAu());
      }
      Throwable taskException = null;
      Phase phase = task.getTaskPhase();
      // Set phase start time the first time a task for that phase starts
      if (phase != null && auStat != null) {
        auStat.startIfNotStarted(phase);
      }
      try {
        switch (task.getType()) {
        case COPY_CU_VERSIONS:
          if (auStat.isAbort()) {
            break;
          }
          log.debug3("Moving CU: " + task.getCu());
          long startC = now();
          CuMover mover = new CuMover(v2Mover, task);
          mover.run();
          task.getCounters().add(CounterType.COPY_TIME, now() - startC);

          log.debug3("Moved CU: " + task.getCu());
          break;
        case CHECK_CU_VERSIONS:
          if (auStat.isAbort()) {
            break;
          }
          log.debug3("Checking CU: " + task.getCu());
          long startCh = now();
          CuChecker checker = new CuChecker(v2Mover, task);
          checker.run();
          task.getCounters().add(CounterType.VERIFY_TIME, now() - startCh);
          if (isGenerateTestErrors) {
            task.addError("No error on " + task.getCu());
          }
          log.debug3("Checked CU: " + task.getCu());
          break;
        case FINISH_AU_BULK:
          // Currently don't check for abort here, as want to return
          // the AU to non-bulk state no matter what.

          // finish the bulk store, copy all Artifact entries to
          // permanent ArtifactIndex
          try {
            long startIndex = now();
            finishBulk(namespace, auStat.getAuId());

            task.getCounters().add(CounterType.INDEX_TIME, now() - startIndex);
            log.debug2("finishBulk took " +
                       StringUtil.timeIntervalToString(now() - startIndex) +
                       ", " + auStat.getAuName());

          } catch (UnsupportedOperationException e) {
            log.warning("finishBulk() not supported");
          }
          break;
        case COPY_AU_STATE:
          if (auStat.isAbort()) {
            break;
          }
          log.debug2("Processing AU state: " + auStat.getAuName());
          long startS = now();
          AuStateMover stateMover = new AuStateMover(v2Mover, task);
          AuStateChecker stateChecker = new AuStateChecker(v2Mover, task);
          if (opType.isCopy()) {
            stateMover.moveAuStateObjects(auStat.getAu());
          } else {
            log.debug2("Skipping AU state copy: " + auStat.getAuName());
          }
          stateChecker.checkAuStateObjects(auStat.getAu());
          if (opType.isCopy()) {
            stateMover.moveAuConfig(auStat.getAu());
          } else {
            log.debug2("Skipping AU config copy: " + auStat.getAuName());
          }
          stateChecker.checkAuConfig(auStat.getAu());
          task.getCounters().add(CounterType.STATE_TIME, now() - startS);
          log.debug2("Processed AU state: " + auStat.getAuName());
          break;
        case FINISH_ALL:
          log.debug2("FINISH_ALL: wait");
          ausLatch.await();
          totalTimers.stop(Phase.TOTAL);
          doneSem.fill();
          break;
        default:
          log.error("Unknown migration task type: " + task.getType());
        }
      } catch (Exception | OutOfMemoryError e) {
        String msg = "Task failed: " + task;
        log.error(msg, e);
        task.addError(msg + ": " + e.toString());
        taskException = e;
      } finally {
        task.countDown();
        task.complete(taskException);
        setThreadName("V2AuMover idle");
      }
    }
  }

  //////////////////////////////////////////////////////////////////////
  // Enqueue tasks
  //////////////////////////////////////////////////////////////////////

  /** Enqueue an arbitrary task into an arbitrary pool.  Arrange for
   * exitPhase() to be called when the task completes */
  void enqueueTask(MigrationTask task, AuStatus auStat,
                   ThreadPoolExecutor executor) {
//     if (auStat.isAbort()) {
//       // XXX correct to call endPhase() here?
//       auStat.endPhase();
//       return;
//     }
    Phase phase = task.getTaskPhase();
    log.debug3("enqueueTask "+task.getType() + ", phase: " + phase);
    CountUpDownLatch latch = null;
    if (phase != null) {
      if (auStat.getLatch(phase) == null) {
        latch = makePhaseEndingLatch(auStat, phase.toString());
        auStat.setLatch(phase, latch);
      } else {
        latch = auStat.getLatch(phase);
      }
    }
    task.setAuStatus(auStat);
    task.setCounters(auStat.getCounters());
    task.setCountDownLatch(latch);
    executor.execute(new TaskRunner(this, task));
  }

  /**
   * Enqueue a copy task for each CU in the AU.  Will block if the
   * pool's queue fills.  Arrange for exitPhase() to be called when
   * all the CuMover tasks have completed */
  void enqueueCopyAuContent(AuStatus auStat) {
    CountUpDownLatch latch = makePhaseEndingLatch(auStat, "Copy");
    auStat.setLatch(Phase.COPY, latch);
    ArchivalUnit au = auStat.getAu();
    log.debug2("Enqueueing CU copies: " + au.getName());
    // Queue copies for all CUs in the v1 repo.
    for (CachedUrl cu : getCuIterable(au)) {
      if (auStat.isAbort()) {
        break;
      }
      auStat.setHasV1Content(true);
      MigrationTask task = MigrationTask.copyCuVersions(this, au, cu)
        .setCounters(auStat.getCounters())
        .setAuStatus(auStat)
        .setCountDownLatch(latch);
      latch.countUp();
      copyExecutor.execute(new TaskRunner(this, task));
    }
    latch.countDown();
  }

  /**
   * Like enqueueCopyAuContent() but enqueue a copy task for each
   * failed CU */
  void enqueueRetryCopyAuContent(AuStatus auStat) {
    List<FailedCu> failedCus = getAuFailedCus(auStat.getAuId());
    if (failedCus == null || failedCus.isEmpty()) {
      log.debug("No CU copy retries to enqueue: " + auStat.getAuName());
      exitPhase(auStat);
      return;                           // shouldn't get here
    }
    CountUpDownLatch latch = makePhaseEndingLatch(auStat, "CopyRetry");
    auStat.setLatch(Phase.RETRY, latch);
    ArchivalUnit au = auStat.getAu();
    log.debug("Enqueueing CU copy retries: " + au.getName());
    // Queue copies for all failed CUs in the AU.
    for (ListIterator<FailedCu> iter = failedCus.listIterator(); iter.hasNext();) {
      FailedCu fcu = iter.next();
      CachedUrl cu = fcu.noVerCu;
      if (auStat.isAbort()) {
        break;
      }
      // Remove FailedCu items as they're processed.  Might matter if
      // we add Failed CU processing to verify phase
      iter.remove();
      MigrationTask task = MigrationTask.retryCuVersions(this, au, cu)
        .setCounters(auStat.getCounters())
        .setAuStatus(auStat)
        .setCountDownLatch(latch);
      latch.countUp();
      copyExecutor.execute(new TaskRunner(this, task));
      }
    latch.countDown();
  }

  /**
   * Enqueue a verify task for each CU in the AU.  Will block if the
   * pool's queue fills.  Arrange for exitPhase() to be called when
   * all the CuChecker tasks have completed */
  void enqueueVerifyAuContent(AuStatus auStat) {
    CountUpDownLatch latch = makePhaseEndingLatch(auStat, "Verify");
    auStat.setLatch(Phase.VERIFY, latch);
    ArchivalUnit au = auStat.getAu();
    log.debug2("Enqueueing CU verifies: " + au.getName());
    // Queue compares for all CUs in the v1 repo.
    for (CachedUrl cu : getCuIterable(au)) {
      if (auStat.isAbort()) {
        break;
      }
      auStat.setHasV1Content(true);
      if (opType == OpType.VerifyOnly && !existsInV2(au)) {
        // If VerifyOnly, short circuit if no content in V2
        log.debug2("Verify content: AU missing from V2: " + au.getName());
        auStat.addError("Not present in V2 repository");
        enterPhase(auStat, Phase.FINISH);
        break;
      }
      MigrationTask task = MigrationTask.checkCuVersions(this, auStat.getAu(), cu)
        .setAuStatus(auStat)
        .setCounters(auStat.getCounters())
        .setCountDownLatch(latch);
      latch.countUp();
      verifyExecutor.execute(new TaskRunner(this, task));
    }
    latch.countDown();
  }

  /** Enqueue a FINISH_ALL task */
  void enqueueFinishAll() {
    MigrationTask task = MigrationTask.finishAll(this);
    miscExecutor.execute(new TaskRunner(this, task));
  }

  /**
   * Return a CountUpDownLatch initialzied to 1, which, when it counts
   * down to zero, causes the AU's current phase to end.
   */
  CountUpDownLatch makePhaseEndingLatch(AuStatus auStat, String name) {
    CountUpDownLatch latch = new CountUpDownLatch(1, name);
    latch.setRunAtZero(() -> auStat.endPhase());
    return latch;
  }

  //////////////////////////////////////////////////////////////////////
  // V2 repo and cfg clients
  //////////////////////////////////////////////////////////////////////

  /**
   * Check V2 service status for ready
   *
   * @return true if status for repository  is ready, false if either are not ready
   * @throws IOException if server is unable to return status.
   */
  void checkV2ServicesAvailable() throws IOException {
    String checking = null;
    try {
      log.info("Checking V2 Repository Status");
      checking = "V2 Repository Service";
      repoStatus = repoStatusApiClient.getStatus();
      if (repoStatus == null || !repoStatus.getReady()) {
        throw new IOException("V2 Repository Service is not ready");
      }
      log.info("Checking V2 Configuration Status");
      checking = "V2 Configuration Service";
      cfgStatus = cfgStatusApiClient.getStatus();
      if (cfgStatus == null || !cfgStatus.getReady()) {
        throw new IOException("V2 Configuration Service is not ready");
      }
      fetchDiskSpace();
    } catch (Exception e) {
      if (checking != null) {
        currentStatus = checking + " not ready";
      } else {
        currentStatus = "V2 services not ready";
      }
      throw new ServiceUnavailableException("Couldn't fetch service status", e);
    }
  }

  public String getTargetHostName() {
    return hostName;
  }

  public String getCfgSvcVersion() {
    return cfgStatus.getLockssVersion();
  }

  public String getRepoSvcVersion() {
    return repoStatus != null ?
      repoStatus.getLockssVersion() : "Unknown version";
  }

  public String getLocalVersion() {
    return ConfigManager.getDaemonVersion().displayString();
  }

  /**
   * Get all of the Aus known to the V2 repository, and record as migrated
   * those AUs V2 has that this daemon doesn't.
   * @throws IOException if repostitory is unreachable.
   */
  void getV2Aus() throws IOException {
    // get the aus known by the v2 repository
    try {
      AuidPageInfo pageInfo;
      String token = null;
      do {
        pageInfo = repoAusApiClient.getAus(namespace, null, token);
        v2Aus.addAll(pageInfo.getAuids());
        token = pageInfo.getPageInfo().getContinuationToken();
      } while (!isAbort() && !StringUtil.isNullString(token));
    } catch (ApiException apie) {
      if (apie.getCode() != 404) {
        //LockssRestServiceException: The namespace does not exist
        String err = "Error occurred while retrieving V2 AU list: " + apie.getMessage();
        totalCounters.addError(err);
        log.error(err, apie);
        String msg = apie.getCode() == 0 ? apie.getMessage()
          : apie.getCode() + " - " + apie.getMessage();
        throw new IOException("Unable to get AU List from V2 Repository: " + msg);
      }
      // 404: the namespace doesn't exist yet, so the repository has no AUs
    }
    recordAusMigratedToV2();
  }

  /**
   * Record here the AUs that V2 has, in its repository or configured in
   * its configuration service, but that this daemon has neither
   * configured nor running, so that Add AUs doesn't offer them.  They
   * were migrated and deleted, possibly before this daemon kept the
   * record (lockss-engineering-tasks#753).  Not done in a dry run.
   */
  void recordAusMigratedToV2() {
    if (isDryRun()) {
      log.debug("Dry run, not recording AUs migrated to V2");
      return;
    }
    Set<String> auids = new HashSet<>(v2Aus);
    try {
      // The configuration service also has the AUs migrated without
      // content, which the repository doesn't list
      // content, which the repository doesn't list.  GET /aus is
      // paginated like the repository's.
      String token = null;
      do {
        AuConfigPageInfo page = cfgAusApiClient.getAllAuConfig(null, token);
        for (AuConfiguration auc : page.getAuConfigs()) {
          auids.add(auc.getAuId());
        }
        token = page.getPageInfo() == null ? null
          : page.getPageInfo().getContinuationToken();
      } while (!isAbort() && !StringUtil.isNullString(token));
    } catch (ApiException apie) {
      // Not fatal: the repository's AUs are recorded now, the rest at the
      // next run
      log.warning("Couldn't get V2 AU configurations, recording only the AUs with content: "
                  + apie.getMessage());
    }
    int n = pluginManager.recordMigratedAuids(auids);
    if (n > 0) {
      String msg = "Recorded " + StringUtil.numberOfUnits(n, "AU") +
        " migrated to V2 but not configured here";
      log.info(msg);
      logReport(msg);
    }
  }

  CuIterable getCuIterable(ArchivalUnit au) {
    CuIterable iter = au.getAuCachedUrlSet().getCuIterable();
    iter.setIncludedOnly(includedOnly);
    return iter;
  }

  // Here mostly to make stack traces easier to read
  void startBulk(String namespace, String auid) throws ApiException {
    repoAusApiLongCallClient.handleBulkAuOp(auid, "start",namespace);
  }

  void finishBulk(String namespace, String auid) throws ApiException {
    repoAusApiLongCallClient.handleBulkAuOp( auid, "finish",namespace);
  }

  /**
   * Implements retry strategy for Okhttp REST client
   */
  public class RetryErrorInterceptor implements Interceptor {

    @Override
    public Response intercept(final Chain chain) throws IOException {
      final Request request = chain.request();
      int tryCount = 0;
      Response response = null;

      // first call is actual call, following are first retries
      int errCode = 0;
      String errMsg = "";
      LockssRestHttpException lrhe = null;
      String msgPrefix = "Exceeded retries: ";
      while ((response == null || (!response.isSuccessful()) && tryCount < maxRetryCount)) {
        if (tryCount > 0 && isAbort()) {
          throw new IOException("Aborted");
        }
        tryCount++;
        try {
          response = chain.proceed(request);
          if (response.isSuccessful()) {
            return response;
          } else {
            errCode = response.code();
            errMsg=response.message();
            String bodyStr = response.body().string();
            lrhe = parseErrorBody(errCode, bodyStr);
            logErrorBody(response, bodyStr, lrhe);
            if (isNonRetryableResponse(errCode, lrhe)) {
              // no retries
              msgPrefix = "Unretryable error: ";
              break;
            }
            // close response before retry
            response.close();
          }
        } catch (final IOException ioe) {
          if (tryCount < maxRetryCount) {
            if (log.isDebug2()) {
              log.debug2("Retrying", ioe);
            } else {
              log.debug("Retrying: " + ioe);
            }
            if (response != null) {
              // close response before retry
              response.close();
            }
          } else {
            if (log.isDebug2()) {
              // already logged the stack trace
              log.debug2("Exceeded retries - exiting: " + ioe);
            } else {
              // log stack trace when give up.
              log.debug("Exceeded retries - exiting", ioe);
            }
//             terminated = true;
            if (response != null) {
              response.close();
            }
            throw ioe;
          }
        }
        if (tryCount < maxRetryCount) {
          // sleep before retrying
          try {
            Thread.sleep(retryBackoffDelay * tryCount);
          } catch (InterruptedException e1) {
            throw new RuntimeException(e1);
          }
        }
      }
      //We've run out of retries and it is not IOException.
      String msg = msgPrefix + errCode + ": " + errMsg;
      log.debug(msg);
      response.close();
      if (errCode == 501) {
        throw new UnsupportedOperationException(msg);
      }
      // parseErrorBody() never returns null.  A fallback LRHE (empty or
      // unparseable body) has no error and an empty message; it carries
      // less information than the status line, so throw the IOException
      // in that case as before.
      if (lrhe != null && (!StringUtil.isNullString(lrhe.getMessage())
                           || !StringUtil.isNullString(lrhe.getError()))) {
        throw lrhe;
      }
      throw new IOException(msg);
    }
  }

  static boolean isNonRetryableResponse(int errCode,
                                        LockssRestHttpException lrhe) {
    switch (errCode) {
    case 400:
    case 401:
    case 403:
    case 404:
    case 501:
      return true;
    case 500:
    case 507:                         // Insufficient Storage
      return lrhe != null && isNoSpaceMessage(lrhe.getMessage());
    default:
      return false;
    }
  }

  public static boolean isNoSpaceMessage(String msg) {
    return StringUtils.containsIgnoreCase(msg, "No space");
  }

  /**
   * Parse the body of a non-2xx V2 REST response into a
   * LockssRestHttpException.  Handles both error shapes the V2 services
   * produce:
   * <ul>
   * <li>flat (Spring controller advice):
   * <code>{"timestamp":..,"status":500,"error":"..","message":"..","path":".."}</code>,
   * mapped directly onto LockssRestHttpException;</li>
   * <li>nested (lockss-core JsonUtil.toJsonError):
   * <code>{"error":{"code":500,"message":".."}}</code>, mapped to
   * status = error.code (httpStatus if absent), message = error.message,
   * error = the raw JSON text of the nested object.</li>
   * </ul>
   * For an empty, null, or unparseable body, or any body that is not a
   * JSON object, returns an LRHE with status = httpStatus and message =
   * the trimmed raw body (possibly empty).  Never returns null and never
   * throws a JsonParseException.
   */
  static LockssRestHttpException parseErrorBody(int httpStatus, String body) {
    String raw = body == null ? "" : body.trim();
    if (raw.isEmpty()) {
      return new LockssRestHttpException(httpStatus, raw);
    }
    try {
      JsonElement el = JsonParser.parseString(raw);
      if (el == null || !el.isJsonObject()) {
        return new LockssRestHttpException(httpStatus, raw);
      }
      JsonObject obj = el.getAsJsonObject();
      JsonElement err = obj.get("error");
      if (err != null && err.isJsonObject()) {
        JsonObject errObj = err.getAsJsonObject();
        int status = httpStatus;
        JsonElement code = errObj.get("code");
        if (code != null && code.isJsonPrimitive()
            && code.getAsJsonPrimitive().isNumber()) {
          status = code.getAsInt();
        }
        String message = raw;
        JsonElement msg = errObj.get("message");
        if (msg != null && msg.isJsonPrimitive()) {
          message = msg.getAsString();
        }
        return new LockssRestHttpException(status, errObj.toString(), message);
      }
      LockssRestHttpException lrhe =
        new Gson().fromJson(el, LockssRestHttpException.class);
      if (lrhe == null) {
        return new LockssRestHttpException(httpStatus, raw);
      }
      return lrhe;
    } catch (RuntimeException e) {
      log.debug2("Couldn't parse error body: " + raw, e);
      return new LockssRestHttpException(httpStatus, raw);
    }
  }

  void logErrorBody(Response response, String bodyStr,
                    LockssRestHttpException lrhe) {
    try {
      StringBuilder sb = new StringBuilder();
      sb.append("Error response returned: ").append(response.code());
      if (!StringUtil.isNullString(response.message())) {
        sb.append(", ").append(response.message());
      }
      if (log.isDebug2()) {
        sb.append(", Headers: ");
        response.headers().forEach(header -> sb.append(header.getFirst()).append(": ").append(header.getSecond()));
      }
      if (lrhe != null) {
        sb.append(", body: ").append(lrhe.toString());
      } else {
        if (!StringUtil.isNullString(bodyStr)) {
          try {
            sb.append(", body: ").append(bodyStr);
          } catch (IllegalStateException e) {
            sb.append("[body already closed]");
          }
        }
      }
      log.debug(sb.toString());
    }
    catch (Exception e) {
      log.error("Exception trying to retrieve error response body", e);
    }
  }

  //////////////////////////////////////////////////////////////////////
  // Failed CU record keeping
  //////////////////////////////////////////////////////////////////////

  /** A versionless CU some of whose versions failed, with the list of
   * specific failures. */
  static class FailedCu {
    CachedUrl noVerCu;
    List<FailedCuVer> failedCus = new ArrayList<>(2);

    FailedCu(CachedUrl cu) {
      this.noVerCu = cu;
    }

    void addFailedCuVer(FailedCuVer fcuv) {
      failedCus.add(fcuv);
    }

    public String toString() {
      return "[failed: " + noVerCu + failedCus + "]";
    }
  }

  static class FailedCuVer {
    String auid;
    CachedUrl cu;
    String v2Url;
    String namespace;
    long collectionDate;
    Type failType;

    enum Type {Copy, Verify}

    FailedCuVer(String auid, CachedUrl cu, String v2Url, String namespace,
             long collectionDate, Type failType) {
      this.auid = auid;
      this.cu = cu;
      this.v2Url = v2Url;
      this.namespace = namespace;
      this.collectionDate = collectionDate;
      this.failType = failType;
    }

    public String toString() {
      return "[fcus: " + cu + "]";
    }
  }

  // Maps AUID to list of FailedCus
  private Map<String,List<FailedCu>> failedCuMap = new HashMap<>();

  void addAuFailedCu(String auid, FailedCu fcu) {
    synchronized (failedCuMap) {
      List<FailedCu> lst = failedCuMap.get(auid);
      if (lst == null) {
        lst = new ArrayList<>();
        failedCuMap.put(auid, lst);
      }
      lst.add(fcu);
    }
  }

  List<FailedCu> getAuFailedCus(String auid) {
    return failedCuMap.get(auid);
  }



  //////////////////////////////////////////////////////////////////////
  // Accessors
  //////////////////////////////////////////////////////////////////////

  public int getMaxVersions(String auidPat, String url) {
    return maxVersionsAuidMap.getMatch(auidPat, Integer.MAX_VALUE);
  }

  /** Return true if only URLs included by the crawl rules should be
   * migrated */
  public boolean isIncludedOnly() {
    return includedOnly;
  }

  public boolean isCompareBytes() {
    return isCompareBytes;
  }

  public boolean isCompareEvenIfVersionMismatch() {
    return isCompareEvenIfVersionMismatch;
  }

  StreamingArtifactsApi getRepoArtifactsApiClient() {
    return repoArtifactsApiClient;
  }

  StreamingArtifactsApi getRepoArtifactsApiLongCallClient() {
    return repoArtifactsApiLongCallClient;
  }

  public String getNamespace() {
    return namespace;
  }

  public org.lockss.laaws.api.cfg.AusApi getCfgAusApiClient() {
    return cfgAusApiClient;
  }

  public org.lockss.laaws.api.cfg.UsersApi getCfgUsersApiClient() {
    return cfgUsersApiClient;
  }

  public org.lockss.laaws.api.cfg.ConfigApi getCfgConfigApiClient() {
    return cfgConfigApiClient;
  }

  // Cookie not needed in this context
  public synchronized String makeCookie() {
    return null;
  }

  public Collection<String> getKnownV2Aus() {
    return v2Aus;
  }

  public long getDbCopyTimeout() {
    return dbCopyTimeout;
  }

  public CompoundLinearSlope getDbSizeCheckIntervalCurve() {
    return dbSizeCheckIntervalCurve;
  }

  //////////////////////////////////////////////////////////////////////
  // Utility classes
  //////////////////////////////////////////////////////////////////////

  /**
   * Reference-counted holder for a per-plugin restart-coordination lock.
   * Created by the batch scheduler with an initial count of 1 (the
   * scheduler's own ref) and one additional increment per AU scheduled.
   * Each AU's {@code Action.FinishAu} calls {@link #decrement()}; the
   * scheduler also calls {@link #decrement()} once after enqueuing its
   * batch.  When the count hits 0 the underlying
   * {@link SemaphoreMap.SemaphoreLock} is closed, releasing the
   * per-plugin lock so plugin reload (or another batch on the same
   * plugin) can proceed.
   */
  public static class BatchLockToken {
    private final String pkey;
    private final SemaphoreMap<String>.SemaphoreLock lock;
    private final AtomicInteger count = new AtomicInteger(1);

    public BatchLockToken(String pkey, SemaphoreMap<String>.SemaphoreLock lock) {
      this.pkey = pkey;
      this.lock = lock;
    }

    public String getPkey() {
      return pkey;
    }

    public void increment() {
      count.incrementAndGet();
    }

    /**
     * Decrement; release the underlying lock when count reaches 0.
     */
    public void decrement() {
      if (count.decrementAndGet() == 0) {
        try {
          lock.close();
        } catch (IOException e) { /* never */ }
      }
    }
  }

  /** Argument block from MigrateContent servlet */
  public static class Args {
    String host;
    String uname;
    String upass;
    OpType opType;
    boolean isCompareContent;
    boolean isSkipFinished;
    ArchivalUnit au;
    List<Pattern> selPatterns;
    Collection<Plugin> plugins;
    Collection<ArchivalUnit> aus;
    Collection<String> auids;
    Collection<String> skippedAuids;
    String auidsFilename;
    String pluginSel;

    public Args setHost(String host) {
      this.host = host;
      return this;
    }
    public String getHost() {
      return host;
    }
    public Args setUname(String uname) {
      this.uname = uname;
      return this;
    }
    public Args setUpass(String upass) {
      this.upass = upass;
      return this;
    }
    public Args setOpType(OpType type) {
      this.opType = type;
      return this;
    }
    public OpType getOpType() {
      return opType;
    }
    public Args setCompareContent(boolean val) {
      this.isCompareContent = val;
      return this;
    }
    public boolean getCompareContent() {
      return isCompareContent;
    }
    public Args setSkipFinished(boolean val) {
      this.isSkipFinished = val;
      return this;
    }
    public boolean getSkipFinished() {
      return isSkipFinished;
    }
    public Args setPlugins(Collection<Plugin> plugs) {
      this.plugins = plugs;
      this.selPatterns = null;
      return this;
    }
    public Args setPluginSel(String pluginSel) {
      this.pluginSel = pluginSel;
      return this;
    }
    public String getPluginSel() {
      return pluginSel;
    }
    public Args setSelPatterns(List<Pattern> selPatterns) {
      this.selPatterns = selPatterns;
      this.plugins = null;
      return this;
    }
    public Args setAu(ArchivalUnit au) {
      this.au = au;
      return this;
    }

    public Args setAus(Collection<ArchivalUnit> aus) {
      this.aus = aus;
      return this;
    }

    public Args setAuids(Collection<String> auids) {
      this.auids = auids;
      return this;
    }

    public Args setAuidsFilename(String auidsFilename) {
      this.auidsFilename = auidsFilename;
      return this;
    }

    public Args addSkippedAuid(String auid) {
      if (skippedAuids == null) {
        skippedAuids = new ArrayList<>();
      }
      skippedAuids.add(auid);
      return this;
    }

    public String toString() {
      return "[Args: " + opType + "]";
    }
  }

  static class ServiceUnavailableException extends IOException {
    public ServiceUnavailableException(String msg) {
      super(msg);
    }
    public ServiceUnavailableException(String msg, Throwable t) {
      super(msg);
      initCause(t);
    }
    public ServiceUnavailableException(Throwable t) {
      super();
      initCause(t);
    }
  }

  //////////////////////////////////////////////////////////////////////
  // Thread pools, config specification and creation.
  //////////////////////////////////////////////////////////////////////

  static class ExecSpec {
    int queueSize;
    int coreThreads;
    int maxThreads;
  }

  ExecSpec parsePoolSpec(String spec) {
    return parsePoolSpecInto(spec, new ExecSpec());
  }

  ExecSpec parsePoolSpecInto(String spec, ExecSpec eSpec) {
    List<String> specList = StringUtil.breakAt(spec, ";", 3, false, true);
    switch (specList.size()) {
    case 3: eSpec.maxThreads = Integer.parseInt(specList.get(2));
    case 2: eSpec.coreThreads = Integer.parseInt(specList.get(1));
    case 1: eSpec.queueSize = Integer.parseInt(specList.get(0));
    }
    // if no explicit maxThreads, make it same as coreThreads
    if (specList.size() == 2) {
      eSpec.maxThreads = eSpec.coreThreads;
    }
    return eSpec;
  }

  ThreadPoolExecutor createOrReConfigureExecutor(ThreadPoolExecutor executer,
                                                 Configuration config,
                                                 String specParam,
                                                 String defaultSpec) {
    String spec = config.get(specParam);
    // Set default for each field
    ExecSpec eSpec = parsePoolSpec(defaultSpec);
    // Override from param
    eSpec = parsePoolSpecInto(spec, eSpec);
    // If illegal, use default
    if (eSpec.coreThreads > eSpec.maxThreads) {
      log.warning("coreThreads (" + eSpec.coreThreads +
                  ") must be less than maxThreads (" + eSpec.maxThreads + ")");
      eSpec = parsePoolSpec(defaultSpec);
    }
    long threadTimeout =
      config.getTimeInterval(PARAM_THREAD_TIMEOUT, DEFAULT_THREAD_TIMEOUT);
    if (executer == null) {
      return makeExecutor(eSpec.queueSize, threadTimeout,
                          eSpec.coreThreads, eSpec.maxThreads);
    } else {
      executer.setCorePoolSize(eSpec.coreThreads);
      executer.setMaximumPoolSize(eSpec.maxThreads);
      executer.setKeepAliveTime(threadTimeout, TimeUnit.MILLISECONDS);
      // Can't change queue capacity, would need to copy to new queue
      // which requires awkward locking/synchronzation?
      return executer;
    }
  }

  public ThreadPoolExecutor makeExecutor(int queueMax, long threadTimeout,
                                         int coreThreads, int maxThreads) {
    ThreadPoolExecutor exec =
      new BlockingThreadPoolExecutor(coreThreads, maxThreads,
                                     threadTimeout, TimeUnit.MILLISECONDS,
                                     new LinkedBlockingQueue<>(queueMax));
    exec.allowCoreThreadTimeOut(true);
    return exec;
  }

  /** A ThreadPoolExecutor that blocks submitters until their request
   * can be accepted (i.e., there is room in the queue), by sleeping
   * and looping until execute() succeeds.  The Semaphore ensures that
   * execute() calls succeed in the order they were made.  Without it,
   * threads in the retry loop could get stuck artibrarily long
   * repeatedly sleep()ing while others make successful requests
   * (either initially or as retries) and refill the queue.
   */
  class BlockingThreadPoolExecutor extends ThreadPoolExecutor {
    Semaphore sem = new Semaphore(1, true);

    public BlockingThreadPoolExecutor(int corePoolSize,
                                      int maximumPoolSize,
                                      long keepAliveTime,
                                      TimeUnit unit,
                                      BlockingQueue<Runnable> workQueue) {
      super(corePoolSize, maximumPoolSize, keepAliveTime, unit, workQueue);
    }

    @Override
    public void execute(Runnable command) {
      try {
        while (true) {
          try {
            super.execute(command);
            return;
          } catch (RejectedExecutionException e) {
            if (isShutdown()) {
              throw e;
            }
            Thread.sleep(executorRetryInterval);
            if (isShutdown()) {
              throw e;
            }
          }
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
        throw new RejectedExecutionException("Producer interrupted", ie);
      }
    }
  }

  //////////////////////////////////////////////////////////////////////
  // Thread pool & queue Instrumentation.
  //////////////////////////////////////////////////////////////////////

  public boolean isShowInstrumentation() {
    return isShowInstrumentation;
  }

  public List<String> getInstruments() {
    List<String> res = new ArrayList<>();
    res.add(getExecutorStats("CopyIter", copyIterExecutor));
    res.add(getExecutorStats("RetryIter", retryIterExecutor));
    res.add(getExecutorStats("VerifyIter", verifyIterExecutor));
    res.add(getExecutorStats("Copy", copyExecutor));
    res.add(getExecutorStats("Verify", verifyExecutor));
    res.add(getExecutorStats("Index", indexExecutor));
    res.add(getExecutorStats("StateCopy", stateCopyExecutor));
    res.add(getExecutorStats("Misc", miscExecutor));
    return res;
  }

  public String getExecutorStats(String name, ThreadPoolExecutor executor) {
    StringBuilder sb = new StringBuilder();
    sb.append(name);
    sb.append(" ");
    sb.append("Threads: ");
    sb.append(executor.getPoolSize());
    sb.append("/");
    sb.append(executor.getLargestPoolSize());
    sb.append("/");
    sb.append(executor.getMaximumPoolSize());
    sb.append(", ");
    sb.append(executor.getActiveCount());
    sb.append(" active, ");
    sb.append(StringUtil.bigNumberOfUnits(executor.getTaskCount(), "task"));
    sb.append(" started");
    BlockingQueue queue = executor.getQueue();
    int size = queue.size();
    sb.append(", queue size: ");
    sb.append(size);
    sb.append("/");
    sb.append(size + queue.remainingCapacity());
    return sb.toString();
  }

  //////////////////////////////////////////////////////////////////////
  // Statistics and status keeping and reporting
  //////////////////////////////////////////////////////////////////////

  private long startTime;
  private long totalRunTime = 0;
  private File reportFile;
  private File errorFile;
  private PrintWriter reportWriter;
  private PrintWriter errorWriter;

  private String currentStatus;
  private String waitingMsg;
  private String finalStatus;
  private String whichAus;
  private boolean running = true; // init true avoids race while starting
  private boolean hasBeenStarted = false;

  private long totalAusToMove = 0;
  private long totalAusMoved = 0;
  private long totalAusPartiallyMoved = 0; // also included in totalAusMoved
  private long totalAusSkipped = 0;
  private long totalAusEmpty = 0;
  private long totalAusWithErrors = 0;
  private StringBuilder auErrorReport = new StringBuilder();
  private OpTimers totalTimers = new OpTimers(this);
  private Counters totalCounters = totalTimers.getCounters();

  private Map<String,AuStatus> activeAus = new LinkedHashMap<>();
  private Map<String,AuStatus> finishedAus = new LinkedHashMap<>();
  private List<String> finishedOthers = new ArrayList<>();

  /**
   * Return a string describing the current progress, or completion state.
   */
  public List<String> getCurrentStatus() {
    List<String> res = new ArrayList<>();
    String errstat = getErrorStatus();
    StringBuilder sb = new StringBuilder();
    sb.append("Status: ");
    if (STATUS_MIGRATING_DATABASE.equals(currentStatus)) {
      sb.append(currentStatus);
      res.add(sb.toString());
      sb = new StringBuilder();
      sb.append("Copied ");
      sb.append(StringUtil.sizeToString(dbBytesCopied));
      sb.append( " of ");
      sb.append(StringUtil.sizeToString(dbBytesTotal));
      sb.append(" in ");
      sb.append(dbCopyDuration);
      res.add(sb.toString());
    }
    else if (STATUS_RUNNING.equals(currentStatus)) {
      if (opType == OpType.CopySystemSettings) {
        sb.append(currentStatus);
      }
      else {
        if (!isAbort()) {
          switch (opType) {
            case CopyOnly:
              sb.append("Copying");
              break;
            case CopyAndVerify:
              sb.append("Copying and verifying");
              break;
            case VerifyOnly:
              sb.append("Verifying");
              break;
          }

          if (isCompareBytes) sb.append(" and comparing");
        } else {
          sb.append("Aborting");
        }

        sb.append(String.format(", %s to %s, processed %d of %d AUs",
                                whichAus, hostName,
                                totalAusMoved, totalAusToMove));
      }

      if (errstat.length() != 0) {
        sb.append(", ");
        sb.append(errstat);
      }
      res.add(sb.toString());
      if (waitingMsg != null) {
        res.add(waitingMsg);
      }
      sb = new StringBuilder();
      totalTimers.addCounterStatus(sb, opType);
      res.add(sb.toString());
    } else {
      sb.append(getIdleStatus());
      if (errstat.length() != 0) {
        sb.append(", ");
        sb.append(errstat);
      }
      res.add(sb.toString());
      res.add(currentStatus);
    }
    if (totalCounters.getVal(CounterType.CONTENT_BYTES_MOVED) >
        nextDiskSpaceFetchBytes ||
        totalCounters.getVal(CounterType.ARTIFACTS_MOVED) >
        nextDiskSpaceFetchArtifacts ||
        TimeBase.nowMs() > nextDiskSpaceFetchTime) {
      fetchDiskSpace();
    }
    if (finalStatus != null) {
      res.add(finalStatus);
    }
    if (currentDiskSpace != null) {
      res.add(currentDiskSpace);
    }
    return res;
  }

  String getIdleStatus() {
    if (isAbort()) {
      if (!StringUtil.isNullString(abortReason)) {
        return abortReason;
      } else {
        return "Aborted";
      }
    }
    if (isStop()) {
      if (!StringUtil.isNullString(stopReason)) {
        return stopReason;
      } else {
        return "Stopped";
      }
    }
    if (hasBeenStarted) {
      if (isFailed()) {
        return "Failed";
      } else if (isRunning()) {
        return "Starting";
      } else {
        return "Done";
      }
    }
    // Pretty kludgey
    if ("Checking V2 services".equals(currentStatus)) {
      return "Starting";
    }
    return "Idle";
  }

  String getErrorStatus() {
    int errors = totalCounters.getErrorCount();
    int warnings = totalCounters.getWarningCount();
    List<String> lst = new ArrayList<>(2);
    if (errors != 0) {
      lst.add(StringUtil.numberOfUnits(errors, "error"));
    }
    if (warnings != 0) {
      lst.add(StringUtil.numberOfUnits(warnings, "warning"));
    }
    return StringUtil.separatedString(lst, ", ");
  }

  public List<String> getActiveStatusList() {
    Map<String,AuStatus> auStats;
    synchronized (activeAus) {
      auStats = new LinkedHashMap<>(activeAus);
    }
    List<String> res = new ArrayList<>();
    for (AuStatus auStat : auStats.values()) {
      String one = getOneAuStatus(auStat, excludeQueuedTasks);
      if (one != null) {
        res.add(one);
      }
    }
    return res;
  }

//   public List<String> getFinishedStatusList() {
//     Map<String,AuStatus> auStats;
//     synchronized (finishedAus) {
//       auStats = new LinkedHashMap<>(finishedAus);
//     }
//     List<String> res = new ArrayList<>();
//     for (AuStatus auStat : auStats.values()) {
//       String one = getOneAuStatus(auStat, true);
//       if (one != null) {
//         res.add(one);
//       }
//     }
//     return res;
//   }

  public int getFinishedStatusCount() {
    int res = 0;
    synchronized (finishedOthers) {
      res += finishedOthers.size();
    }
    synchronized (finishedAus) {
      res += finishedAus.size();
    }
    return res;
  }

  public List<String> getFinishedStatusPage(int index, int size) {
    List<String> res = new ArrayList<>();
    int ix = 0;
    int ctr = 0;
    synchronized (finishedOthers) {
      for (String str : finishedOthers) {
        if (ctr >= size) {
          break;
        }
        if (ix++ >= index) {
          res.add(str);
          ctr++;
        }
      }
    }
    synchronized (finishedAus) {
      for (AuStatus auStat : finishedAus.values()) {
        if (ctr >= size) {
          break;
        }
        if (ix++ >= index) {
          String one = getOneAuStatus(auStat, false);
          if (one != null) {
            res.add(one);
            ctr++;
          }
        }
      }
      return res;
    }
  }

  // XXX need to enhance to account for verify phase
  private String getOneAuStatus(AuStatus auStat, boolean excludeQueued) {
    Counters ctrs = auStat.getCounters();
    StringBuilder sb = new StringBuilder();
    Phase phase = auStat.getPhase();
    String phaseName = phase.toString();
    if (false && auStat.isAbort()) {
      sb.append("Aborted: ");
    } else {
      switch (auStat.getPhase()) {
      case DONE:
        break;
      case COPY:
      case VERIFY:
      case COPY_STATE:
      case INDEX:
        if (!auStat.hasStarted(phase)) {
          if (excludeQueued) {
            return null;
          }
          phaseName = phase.verb() + " queued";
        }
        break;
      }
      if (!StringUtil.isNullString(phaseName)) {
        sb.append(phaseName);
        sb.append(": ");
      }
    }
    sb.append(auStat.getAuName());
    switch (auStat.getPhase()) {
    case START:
      break;
    case COPY:
    case VERIFY:
      auStat.addCounterStatus(sb, opType, ": ");
      break;
    case DONE:
      if (!auStat.hasV1Content()) {
        sb.append(": No V1 content");
      } else {
        auStat.addCounterStatus(sb, opType, ": ");
      }
      break;
    case QUEUE:
      if (excludeQueued) {
        return null;
      }
      // fall through
    default:
      auStat.addCounterStatus(sb, opType, ": ");
    }
    return sb.toString();
  }

  RepositoryInfo getRepoInfo() throws ApiException {
    // This can get called early
    if (repoRepoApiClient == null) {
      return null;
    }
    RepositoryInfo ri = repoRepoApiClient.getRepositoryInformation();
    log.debug3("repoinfo: " + ri);
    return ri;
  }

  void fetchDiskSpace() {
    try {
      RepositoryInfo ri = getRepoInfo();
      if (ri == null) {
        currentDiskSpace = null;
        return;
      }
      StorageInfo data = ri.getStoreInfo();
      StorageInfo index = ri.getIndexInfo();

      // Record the current free content space and index space
      diskFreeContent = data.getAvailKB() + 1024;
      diskFreeIndex = index.getAvailKB() + 1024;
      // Comp;ute the number of bytes and artifacts at which to next
      // fetch free space
      nextDiskSpaceFetchBytes =
        totalCounters.getVal(CounterType.CONTENT_BYTES_MOVED) +
        (long)diskSpaceXferBytesCurve.getY(diskFreeContent);
      nextDiskSpaceFetchArtifacts =
        totalCounters.getVal(CounterType.ARTIFACTS_MOVED) +
        (long)diskSpaceXferArtifactsCurve.getY(diskFreeIndex);
      // And the next time to fetch this data
      nextDiskSpaceFetchTime = TimeBase.nowMs() + diskSpaceFetchInterval;

      // We have no good way to determine whether content & index are
      // on the same device, so we resort to guessing that if the two
      // StorageInfos are the same, they're the same device.  But,
      // while migration is in progress, the two StorageInfos may
      // differ slightly as they recorded a few milliseconds apart, so
      // we compare the string representations, which usually use much
      // larger units.
      String contentStr =
        String.format("%s used, %s free",
                      data.getPercentUsedString(),
                      StringUtil.sizeKBToString(data.getAvailKB()));
      String indexStr =
        String.format("%s used, %s free",
                      index.getPercentUsedString(),
                      StringUtil.sizeKBToString(index.getAvailKB()));
      if (contentStr.equals(indexStr)) {
        currentDiskSpace = String.format("Target disk space: %s", contentStr);
      } else {
        currentDiskSpace = String.format("Target disk space: Content: %s, Index: %s",
                                         contentStr, indexStr);
      }
    } catch (ApiException e) {
      log.error("Can't get disk space", e);
    }
  }

  private void addAuError(String msg) {
    totalAusWithErrors++;
    auErrorReport.append(msg);
    auErrorReport.append("\n");
  }

  public boolean isRunning() {
    return running;
  }

  public boolean isFailed() {
    return failed;
  }

  public void setFailed(boolean isFailed) {
    this.failed = isFailed;
  }

  public boolean isAbort() {
    return globalAbort;
  }

  public boolean isStop() {
    return globalStop;
  }

  /**
   * Returns the list of errors which occurred while attempting to move the AU(s).
   *
   * @return the list of error strings
   */
  public List<String> getErrors() {
    return totalCounters.getErrors();
  }

  /** Number of entries in the error/warning message list.  Used with
   * {@link #getErrorsPage} for incremental retrieval; see {@link
   * Counters#getErrorListSize}. */
  public int getErrorListSize() {
    return totalCounters.getErrorListSize();
  }

  /** Return a page of the error/warning message list; see {@link
   * Counters#getErrorsPage}. */
  public List<String> getErrorsPage(int index, int size) {
    return totalCounters.getErrorsPage(index, size);
  }

  private void addActiveAu(ArchivalUnit au, AuStatus austat) {
    synchronized (activeAus) {
      activeAus.put(au.getAuId(), austat);
    }
  }

  private void removeActiveAu(ArchivalUnit au) {
    synchronized (activeAus) {
      activeAus.remove(au.getAuId());
    }
  }

  private void addFinishedAu(ArchivalUnit au, AuStatus austat) {
    synchronized (finishedAus) {
      finishedAus.put(au.getAuId(), austat);
    }
  }

  public void addFinishedOther(String str) {
    synchronized (finishedOthers) {
      finishedOthers.add(str);
    }
  }

  public AuStatus getAuStatus(ArchivalUnit au) {
    synchronized (activeAus) {
      if (activeAus.containsKey(au.getAuId())) {
        return activeAus.get(au.getAuId());
      }
    }
    synchronized (finishedAus) {
      if (finishedAus.containsKey(au.getAuId())) {
        return finishedAus.get(au.getAuId());
      }
    }
    return null;
  }

  //////////////////////////////////////////////////////////////////////
  // Report files
  //////////////////////////////////////////////////////////////////////

  public static final DateFormat TIMESTAMP_FMT =
                      new SimpleDateFormat("MM/dd/yy HH:mm:ss zzz");

  public static String nowTimestamp() {
    return TIMESTAMP_FMT.format(new Date());
  }

  /**
   * Open (append) the Report file and error file
   */
  void openReportFiles(Args args) {
    String now = nowTimestamp();
    if (reportWriter == null) {
      reportWriter = openReportFile(reportFile, args, "Report", now);
      writeDeferredMessages(reportWriter, deferredReports);
    }
    if (errorWriter == null) {
      errorWriter = openReportFile(errorFile, args, "Error Report", now);
      writeDeferredMessages(errorWriter, deferredErrorReports);
    }
  }

  private List<String> deferredReports = new ArrayList<>();
  private List<String> deferredErrorReports = new ArrayList<>();

  private void writeDeferredMessages(PrintWriter wrtr, List<String> msgs) {
    for (String x : msgs) {
      wrtr.println(x);
    }
    msgs.clear();
  }

  PrintWriter openReportFile(File file, Args args,
                             String title, String now) {
    PrintWriter res = null;
    try {
      log.info("Writing " + title + " to " + file.getAbsolutePath());
      res = new PrintWriter(Files.newOutputStream(file.toPath(),
                                                  CREATE, APPEND),
                            true);
      res.println("===================================================");
      res.println("  V2 Migration " + title + " - " + now);
      res.println(String.format("  Copying from %s (%s) to %s (%s)",
                                PlatformUtil.getLocalHostname(),
                                getLocalVersion(),
                                args.host, getRepoSvcVersion()));
      res.println("--------------------------------------------------");
      res.println();
      if (res.checkError()) {
        log.warning("Error writing " + title + " file.");
      }
    }
    catch (IOException e) {
      log.error(title + " file will not be written: Unable to open file:" +
                e.getMessage());
    }
    return res;
  }

  String opHeader(Args args) {
    return args.opType + (args.isCompareContent ? " with compare" : "");
  }

  public void logReport(String msg) {
    if (reportWriter == null) {
      deferredReports.add(msg);
    } else {
      synchronized (reportWriter) {
        reportWriter.println(msg);
      }
    }
  }

  public void logReportError(String msg) {
    if (errorWriter == null) {
      deferredErrorReports.add(msg);
    } else {
      synchronized (errorWriter) {
        errorWriter.println(msg);
      }
    }
  }

  public void logReportAndError(String msg) {
    logReport(msg);
    logReportError(msg);
  }

  public void logReportPhase(String msg) {
    logReport("Phase: " + msg);
  }

  /**
   * Update the report for the current AU.
   * @param auStat The AuStatus for this ArchivalUnit.
   */
  void updateReport(AuStatus auStat) {
    if (reportWriter == null) {
      log.error("updateReport called when no reportWriter",
                new Throwable());
      return;
    }
    synchronized (reportWriter) {
      if (auStat == null) {
        log.error("updateReport called with AU that's not running: " +
                  auStat.getAuName(),
                  new Throwable());
        reportWriter.println("updateReport called with AU that's not running: " +
                             auStat.getAuName());
        return;
      }
      StringBuilder sb = new StringBuilder();
      if (!auStat.hasV1Content()) {
        sb.append("No V1 content");
      } else {
        auStat.addCounterStatus(sb, opType);
      }
      String auData = sb.toString();
      reportWriter.println("AU Name: " + auStat.getAuName());
      reportWriter.println("AU ID: " + auStat.getAuId());
      if (auStat.isAbort()) {
        reportWriter.print("Aborted after ");
      }
      reportWriter.println(auData);
      if (!auStat.getErrors().isEmpty()) {
        writeErrors(reportWriter, auStat);
        errorWriter.println("Errors in AU: " + auStat.getAuName());
        errorWriter.println("AU ID: " + auStat.getAuId());
        writeErrors(errorWriter, auStat);
      }
      reportWriter.println();
      if (reportWriter.checkError()) {
        log.warning("Error writing report file.");
      }
    }
  }

  void addError(String errMsg) {
    totalCounters.addError(errMsg);
  }

  void writeErrors(PrintWriter writer, AuStatus auStat) {
    for (String err : auStat.getErrors()) {
      writer.println(" " + err);
    }
    writer.println();
  }

  /**
   * Close the report before exiting
   */
  void closeReports() {
    String now = nowTimestamp();
    closeReport(reportWriter, now);
    closeReport(errorWriter, now);
  }

  void appendTotalSummary(StringBuilder sb) {
    if (opType.isVerifyOnly()) {
      sb.append("Checked ");
    } else {
      sb.append("Copied ");
      if (opType.isVerify()) {
        sb.append("and checked ");
      }
    }
    sb.append(StringUtil.bigNumberOfUnits(totalAusMoved, "AU"));
    if (totalAusPartiallyMoved > 0 ||
        totalAusSkipped > 0 ||
        totalAusWithErrors > 0) {
      List<String> lst = new ArrayList<>();
      if (totalAusSkipped > 0 && opType.isCopy()) {
        lst.add(bigIntFormat(totalAusSkipped) + " previously");
      }
      if (totalAusPartiallyMoved > 0) {
        lst.add(bigIntFormat(totalAusPartiallyMoved) + " partially");
      }
      if (totalAusEmpty > 0) {
        lst.add(bigIntFormat(totalAusEmpty) + " empty");
      }
      if (totalAusWithErrors > 0) {
        lst.add(bigIntFormat(totalAusWithErrors) + " had errors");
      }
      StringUtil.separatedString(lst, " (", ", ", ")", sb);
    }
  }

  void buildFinalStatus() {
    if (opType != null) {
      StringBuilder sb = new StringBuilder();
      appendTotalSummary(sb);
      currentStatus = sb.toString();

      sb = new StringBuilder();
      totalTimers.addCounterStatus(sb, opType);
      finalStatus = sb.toString();
    }
  }

  String addOptionalReason(String type, String msg) {
    if (StringUtil.isNullString(msg)) {
      return type;
    }
    return type + " (" + msg + ")";
  }

  String endStatus() {
    if (isAbort()) {
      return addOptionalReason("Aborted", abortReason);
    }
    if (isStop()) {
      return addOptionalReason("Stopped", stopReason);
    }
    return "Finished";
  }

  void closeReport(PrintWriter writer, String now) {
    if (writer != null) {
      writer.println("--------------------------------------------------");
      writer.println(endStatus() + " with " +
                     StringUtil.bigNumberOfUnits(totalTimers.getErrorCount(),
                                                 "error") +
                     " at " + now);
      writer.println(currentStatus);
      writer.println(finalStatus);
      if (totalAusWithErrors > 0) {
        writer.println("");
        writer.print(StringUtil.bigNumberOfUnits(totalAusWithErrors, "AU"));
        writer.print(" had errors");
        if (migrationMgr.isDeleteMigratedAus()) {
          writer.print(" and were not deleted");
        }
        writer.println(":");
        writer.println(auErrorReport.toString());
        writer.println("");
      }
      writer.println("--------------------------------------------------");
      writer.println("");
      if (writer.checkError()) {
        log.warning("Error writing report file.");
      }

      writer.close();
    }
    log.info(currentStatus);
  }

  private void copyReportsToTarget() throws IOException, ApiException {
    copyReportFileToTarget(reportFile);
    copyReportFileToTarget(errorFile);
  }

  static String MIGRATION_REPORTS_NAMESPACE = "internal";
  static String MIGRATION_REPORTS_AUID =
    "org|lockss|plugin|NamedPlugin&handle~Migration+Reports";

  private void copyReportFileToTarget(File file)
      throws IOException, ApiException {
    // Artifact properties
    Map<String, String> props = new HashMap<>();
    props.put(ArtifactProperties.SERIALIZED_NAME_NAMESPACE,
              MIGRATION_REPORTS_NAMESPACE);
    props.put(ArtifactProperties.SERIALIZED_NAME_AUID, MIGRATION_REPORTS_AUID);
    props.put(ArtifactProperties.SERIALIZED_NAME_URI, file.getName());
    Gson gson = new Gson();
    String prop_str = gson.toJson(props);

    log.debug("Storing " + file.getName() + " in V2 repo");
    Artifact uncommitted =
      getRepoArtifactsApiClient().createArtifact(prop_str, file, null);
    if (uncommitted != null) {
      Artifact committed =
        getRepoArtifactsApiClient().updateArtifact(uncommitted.getUuid(),
                                                   true,
                                                   uncommitted.getNamespace());
      log.debug("Committed " + file.getName() + " to V2 repo");
    }
  }

  //////////////////////////////////////////////////////////////////////
  // Utilities
  //////////////////////////////////////////////////////////////////////

  public String diffString(DiffResult<?> dr) {
    List<String> l = new ArrayList<>();
    for (Diff d : dr.getDiffs()) {
      l.add(d.getFieldName() + ": V1: " + d.getLeft() + ", V2: " + d.getRight());
    }
    return StringUtil.separatedString(l, "; ");
  }

  public static String bigIntFormat(long x) {
    return TH_BIGINT_FMT.get().format(x);
  }

  public static String percentFormat(double x) {
    return TH_PERCENT_FMT.get().format(x);
  }

  public static final Format mdDateFmt =
    FastDateFormat.getInstance("MM/dd/yyyy HH:mm:ss.SSS");

  public static String dateStr(long val) {
    if (val < 1000L) {
      return Long.toString(val);
    }
    return mdDateFmt.format(val);
  }

  long now() {
    return System.currentTimeMillis();
  }

  boolean existsInV2(String auid) {
    return v2Aus.contains(auid);
  }

  boolean existsInV2(ArchivalUnit au ) {
    return v2Aus.contains(au.getAuId());
  }

  public static boolean isEqualUpToFinalSlash(String url, String fetchUrl) {
    return url != null && fetchUrl != null
      && (url.length() + 1 == fetchUrl.length())
      && fetchUrl.startsWith(url)
      && fetchUrl.endsWith("/");
  }

  public String getV2Url(ArchivalUnit au, CachedUrl cu) {
    String v1Url = cu.getUrl();
    String v2Url = null;
    try {
//       v2Url = UrlUtil.normalizeUrl(cu.getProperties().getProperty(CachedUrl.PROPERTY_NODE_URL),
//           au);
      String fetchUrl =
        cu.getProperties().getProperty(CachedUrl.PROPERTY_NODE_URL);
      switch (useFetchUrl) {
      case FINAL_SLASH:
        if (isEqualUpToFinalSlash(v1Url, fetchUrl)) {
          v2Url = fetchUrl;
        }
        break;
      case ALL:
        if (fetchUrl != null) {
          v2Url = fetchUrl;
        }
        break;
      case NONE:
      }
      if (v2Url == null) {
        v2Url = v1Url;
      }
      if (!StringUtil.equalStrings(v2Url, v1Url)) {
        if (isEqualUpToFinalSlash(v1Url, v2Url)) {
          log.debug3("Using fetch URL with slash (" + v2Url +
                     ") in place of CU URL (" + v1Url + ")");
        } else {
          log.debug3("Using fetch URL (" + v2Url +
                     ") in place of CU URL (" + v1Url + ")");
        }
      }
    }
    catch (Exception ex) {
      log.warning("Unable to normalize V1 uri: " + v1Url, ex);
    }
    if (v2Url == null) {
      v2Url = v1Url;
    }
    if(log.isDebug3())
      log.debug3("v1 url=" + v1Url +"  v2 url= " + v2Url);
    return v2Url;
  }

  /**
   * Compile a list of regular expression into a list of Patterns
   *
   * @param regexps the list of java regular expressions
   * @return a list of java regular patterns
   */
  static public List<Pattern> compileRegexps(List<String> regexps) {
    List<Pattern> res = new ArrayList<>();
    for (String re : regexps) {
      res.add(Pattern.compile(re));
    }
    return res;
  }

  /**
   * Return true if string matches any of a list of Patterns
   *
   * @param str  the string we are looking for
   * @param pats the list of compiled java patterns
   * @return true if string matches any pattern, false otherwise.
   */
  static public boolean isMatch(String str, List<Pattern> pats) {
    for (Pattern pat : pats) {
      Matcher matcher = pat.matcher(str);
      if (matcher.find()) {
        return true;
      }
    }
    return false;
  }

  //////////////////////////////////////////////////////////////////////
  // testing getters & setters
  //////////////////////////////////////////////////////////////////////

  void setAuCounters(long urls, long artifacts, long bytes, long contentBytes, long runTime,
      long errors,
      List<String> errs) {
//     auUrlsMoved = urls;
//     auArtifactsMoved = artifacts;
//     auBytesMoved = bytes;
//     auContentBytesMoved = contentBytes;
//     auRunTime = runTime;
//     auErrorCount = errors;
//     auErrors = errs;
  }

  void setTotalCounters(long aus, long urls, long artifacts, long bytes, long contentBytes,
      long runTime, long errors) {
//     totalAusMoved = aus;
//     totalUrlsMoved = urls;
//     totalArtifactsMoved = artifacts;
//     totalBytesMoved = bytes;
//     totalContentBytesMoved = contentBytes;
//     totalRunTime = runTime;
//     totalErrorCount = errors;
  }

  LinkedHashMap<String, LinkedHashSet<String>> getAuMoveQueueByPlugin() {
    return auMoveQueueByPlugin;
  }

  String getUserName() {
    return userName;
  }

  String getUserPass() {
    return userPass;
  }

  File getReportFile() {
    return reportFile;
  }

  String getCfgAccessUrl() {
    return cfgAccessUrl;
  }

  String getRepoAccessUrl() {
    return repoAccessUrl;
  }

  MigrationManager getMigrationMgr() {
    return migrationMgr;
  }
}
