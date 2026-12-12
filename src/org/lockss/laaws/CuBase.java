/*

Copyright (c) 2021-2025 Board of Trustees of Leland Stanford Jr. University,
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

import com.google.gson.Gson;
import org.apache.commons.collections4.ListValuedMap;
import org.apache.commons.collections4.multimap.ArrayListValuedHashMap;
import org.apache.http.*;
import org.apache.http.message.BasicHttpResponse;
import org.apache.http.message.BasicStatusLine;
import org.lockss.laaws.client.ApiException;
import org.lockss.laaws.model.rs.Artifact;
import org.lockss.laaws.model.rs.ArtifactPageInfo;
import org.lockss.laaws.model.rs.ArtifactProperties;
import org.lockss.plugin.AuUtil;
import org.lockss.plugin.CachedUrl;
import org.lockss.repository.*;
import org.lockss.util.CIProperties;
import org.lockss.util.Logger;
import org.lockss.util.StringUtil;
import org.lockss.util.UrlUtil;
import java.util.*;

import static org.lockss.laaws.Counters.CounterType;
import static org.lockss.laaws.V2AuMover.FailedCu;
import static org.lockss.laaws.V2AuMover.FailedCuVer;
import static org.lockss.laaws.MigrationTask.Option;

public class CuBase extends Worker {
  private static final Logger log = Logger.getLogger(CuBase.class);

  protected CachedUrl cu0;
  protected String namespace;
  protected String v1Url;
  protected boolean isPartialContent;
  protected FailedCu fcu;
  protected int maxVersions;

  /** Maps each actual publisher URL from which any of the versions of
   * this CU was collected to a list of CUs (possibly
   * V2CompatCachedUrl) having the proper name for that version in V2.
   * Not strictly necessary now that we don't rely on the order of
   * copies to establish the correct version ordering in V2, but makes
   * the copy & check process simpler.
   */
  protected ListValuedMap<String,CachedUrl> mappedCus =
    new ArrayListValuedHashMap<>();

  /** Accumulates CUs that aren't being added to mappedCus so need to
   * be released. */
  private List<CachedUrl> toRelease;

  protected static StatusLine STATUS_LINE_OK =
    new BasicStatusLine(new ProtocolVersion("HTTP", 1, 1), 200, "OK");


  protected CuBase(V2AuMover auMover, MigrationTask task) {
    super(auMover, task);
    this.cu0 = task.getCu();
    v1Url = cu0.getUrl();
    namespace = auMover.getNamespace();
  }

  private boolean isTrue(String boolstr) {
    return Boolean.parseBoolean(boolstr);
  }

  // This causes an InputStream to be opened on each CU, which 1) may
  // take some time, and 2) consumes a number of File Descriptors
  // equal to the number of versions.  The time to open the files
  // shouldn't be much of an issue in CuMover as they'll be needed
  // soon for the actual copy.  There may be more impact on CuChecker
  // as they'll be used only if it's doing full content compare, If
  // the FD consumption is a problem, that would require a not-simple
  // refactoring, or might be more easily dealt with by limiting the
  // number of versions that are copied (with a config param?)
  void buildCompatMap(CachedUrl cu) {
    maxVersions = auMover.getMaxVersions(auid, cu.getUrl());
    CachedUrl[] v1Versions = cu.getCuVersions();
    toRelease = new ArrayList<>();
    try {
      for (CachedUrl cuVer : v1Versions) {
        String v1Url = cuVer.getUrl();
        // skip malformed, incomplete, inactive, etc. versions
        if (cuVer.getVersion() == 0) {
          log.warning("Skipping malformed version 0 of " + cu);
          toRelease.add(cuVer);
          continue;
        }
        try {
          CIProperties verProps = cuVer.getProperties();
          if (isTrue(verProps.getProperty(RepositoryNodeImpl.INACTIVE_CONTENT_PROPERTY))) {
            log.warning("Skipping inactive version " + cuVer.getVersion() +
                        " of " + cu);
            toRelease.add(cuVer);
            continue;
          }

          String nodeUrl = verProps.getProperty(CachedUrl.PROPERTY_NODE_URL);
          String redirTo = verProps.getProperty(CachedUrl.PROPERTY_REDIRECTED_TO);
          if (UrlUtil.isDirectoryRedirection(v1Url, nodeUrl)) {
            // This was collected as "foo/".  Normally that's not the
            // result of a redirect, so copy it only as "foo/"
            V2CompatCachedUrl v2cuVer = new V2CompatCachedUrl(cuVer, nodeUrl);
            if (v1Url.equals(verProps.getProperty(CachedUrl.PROPERTY_ORIG_URL))) {
              // It was redirected from "foo", but then stored again as
              // "foo/", replacing the redirected-to property.  (The
              // crawler used to do this with "foo?a=b" -> "foo?a=b/".)
              // Copy as both.  BlockHasher must do the same.
              addUpToMax(v1Url, cuVer);
            }
            addUpToMax(nodeUrl, v2cuVer);
          } else if (UrlUtil.isDirectoryRedirection(v1Url, redirTo) ||
                     isUnstoredRedirect(v1Url, redirTo)) {
            // This was redirected from "foo" to "foo/".  Copy as both
            // "foo" and "foo/" to match what V2 would have collected
            V2CompatCachedUrl v2cuVer = new V2CompatCachedUrl(cuVer, redirTo);
            addUpToMax(v1Url, cuVer);
            addUpToMax(redirTo, v2cuVer);
          } else {
            // No slash - V2 name is the same
            addUpToMax(v1Url, cuVer);
          }
        } catch (Exception e) {
          String err = "Couldn't read props for " + cuVer + ", skipping";
          log.warning(err, e);
          task.addError(err);
          // Without this, a CU whose properties cannot be read is neither
          // added to mappedCus nor to toRelease, so its file descriptor is
          // never closed. Over weeks of operation across millions of CUs
          // this can exhaust the process FD limit.
          toRelease.add(cuVer);
        }
      }
    } finally {
      for (CachedUrl relCu : toRelease) {
        AuUtil.safeRelease(relCu);
      }
    }
  }

  /** Return true if the redirect is one that the crawler used to follow
   * without storing the content under the redirected-to name.  It did that
   * if a slash was added to the end of the path, even if there was a query:
   * "foo?a=b" -> "foo/?a=b".  Those are different nodes, so "foo/?a=b" may
   * also have been collected separately, in which case it will be copied
   * from its own node. */
  private boolean isUnstoredRedirect(String from, String redirTo) {
    if (redirTo == null) return false;
    int fromIx = from.indexOf('?');
    int toIx = redirTo.indexOf('?');
    if (fromIx < 0 || toIx < 0 ||
        !from.substring(fromIx).equals(redirTo.substring(toIx)) ||
        !UrlUtil.isDirectoryRedirection(from.substring(0, fromIx),
                                        redirTo.substring(0, toIx))) {
      return false;
    }
    CachedUrl redirCu = cu0.getArchivalUnit().makeCachedUrl(redirTo);
    // Find its content even if it's not in the crawl rules.  Whether such
    // content is migrated from its own node depends on
    // V2AuMover.isIncludedOnly(), but in neither case should it be copied
    // from this one.
    redirCu.setOption(CachedUrl.OPTION_INCLUDED_ONLY, "false");
    return !redirCu.hasContent();
  }

  private boolean maxLogged = false;

  /** Add cuVer to the mappedCus map iff the list associated with
   * v2Url is shorter than maxVersions, otherwise add to toRelease.  If
   * migrating only URLs included by the crawl rules, v2Url must also be
   * included; the CuIterator has checked only the V1 URL. */
  void addUpToMax(String v2Url, CachedUrl cuVer) {
    if (auMover.isIncludedOnly() &&
        !cu0.getArchivalUnit().shouldBeCached(v2Url)) {
      log.debug2("Not copying " + v2Url + ", excluded by crawl rules");
      toRelease.add(cuVer);
      return;
    }
    List<CachedUrl> lst = mappedCus.get(v2Url);
    if (lst == null || lst.size() < maxVersions) {
      mappedCus.put(v2Url, cuVer);
    } else {
      toRelease.add(cuVer);
      if (!maxLogged) {
        log.debug2("Copying only " +
                   StringUtil.numberOfUnits(maxVersions, "version") +
                   " of " + v2Url);
        maxLogged = true;
      }
    }
  }

  protected String cuVersionString(CachedUrl cu) {
    StringBuilder sb = new StringBuilder();
    sb.append(" (ver: ");
    if (cu.getVersion() == 0) {
      sb.append("unknown");
    } else {
      sb.append(cu.getVersion());
    }
    sb.append(")");
    return sb.toString();
  }

  /** Find the exiting artifacts for this URL on the target, return
   * them in a {version -> artifact} map */
  protected Map<Integer,Artifact> getV2ArtifactsForUrl(String auId,
                                                       String v2Url)
      throws ApiException {
    return getV2ArtifactsForUrl(auId, v2Url, false);
  }

  /** Find the existing artifacts for this URL on the target, return
   * them in a {version -> artifact} map.  Process only the most
   * recent maxVersions versions. */
  protected Map<Integer,Artifact> getV2ArtifactsForUrl(String auId,
                                                       String v2Url,
                                                       boolean includeUncommitted)
      throws ApiException {
    String token = null;
    Map<Integer,Artifact> verMap = new HashMap<>();
    log.debug3("Fetching V2 Artifacts for " + v2Url);
    boolean truncated = false;
    do {
      ArtifactPageInfo pageInfo =
        artifactsApi.getArtifacts(auId, namespace, v2Url, null,
                                  "all", includeUncommitted, null, token);
      for (Artifact art : pageInfo.getArtifacts()) {
        if (verMap.size() >= maxVersions) {
          // If we've reached maxVersions and there's another version,
          // truncation occurred
          truncated = true;
          break;
        }
        verMap.put(art.getVersion(), art);
      }
      token = (pageInfo.getPageInfo() != null)
        ? pageInfo.getPageInfo().getContinuationToken()
        : null;
      // If we've reached maxVersions and there's another page,
      // truncation occurred
      truncated |= (verMap.size() >= maxVersions &&
                    !StringUtil.isNullString(token));
    } while (!isAbort() &&
             !StringUtil.isNullString(token) &&
             verMap.size() < maxVersions);
    if (truncated) {
      log.debug2("Found " + verMap.size() + " artifacts (truncated) for " + v2Url);
    } else {
      log.debug3("Found " + verMap.size() + " artifacts for " + v2Url);
    }
    return verMap;
  }

  protected String urlVer(CachedUrl cu) {
    return cu.getUrl() + ":" + cu.getVersion();
  }

  protected void recordFailedCu(String auid, CachedUrl cu, String v2Url,
                                String namespace, long collectionDate,
                                FailedCuVer.Type failType) {

    if (fcu == null) {
      fcu = new FailedCu(cu0);
      auMover.addAuFailedCu(auid, fcu);
    }
    FailedCuVer fcuv = new FailedCuVer(auid, cu, v2Url, namespace,
                                       collectionDate, failType);
    log.debug("Recording failed CU: " + fcuv);
    fcu.addFailedCuVer(fcuv);
  }

}
