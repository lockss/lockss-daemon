/*
 * 2026, Board of Trustees of Leland Stanford Jr. University,
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without modification,
 * are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 * list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 * this list of conditions and the following disclaimer in the documentation and/or
 * other materials provided with the distribution.
 *
 * 3. Neither the name of the copyright holder nor the names of its contributors
 * may be used to endorse or promote products derived from this software without
 * specific prior written permission.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
 * ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
 * WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
 * ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
 * (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
 * LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
 * ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 *  (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
 *  SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package org.lockss.laaws;

import java.io.*;
import java.util.*;
import org.lockss.config.*;
import org.lockss.daemon.*;
import org.lockss.plugin.*;
import org.lockss.plugin.base.*;
import org.lockss.repository.*;
import org.lockss.test.*;
import org.lockss.util.*;

/**
 * Tests that the CU versions the migrator builds from damaged V1
 * repository nodes (lockss-engineering-tasks#751) are repaired before
 * they're mapped to V2 names.
 */
public class TestCuBase extends LockssTestCase {
  static final String URL = "http://www.example.com/testDir/leaf1";

  MockLockssDaemon theDaemon;
  MyMockArchivalUnit mau;
  LockssRepository repo;
  V2AuMover mover;

  public void setUp() throws Exception {
    super.setUp();
    setUpDiskSpace();
    theDaemon = getMockLockssDaemon();
    mau = new MyMockArchivalUnit();
    MockPlugin plugin = new MockPlugin();
    plugin.initPlugin(theDaemon);
    mau.setPlugin(plugin);
    repo = theDaemon.getLockssRepository(mau);
    repo.startService();
    theDaemon.getNodeManager(mau).startService();
    mover = new V2AuMover();
  }

  public void tearDown() throws Exception {
    repo.stopService();
    super.tearDown();
  }

  RepositoryNode createVersions(int n) throws Exception {
    RepositoryNode node =
      TestRepositoryNodeImpl.createLeaf(repo, URL, "content 1", null);
    for (int ix = 2; ix <= n; ix++) {
      TestRepositoryNodeImpl.createContentVersion(node, "content " + ix, null);
    }
    return node;
  }

  CuBase buildCompatMap() {
    CachedUrl cu = mau.makeCachedUrl(URL);
    MigrationTask task = MigrationTask.copyCuVersions(mover, mau, cu)
      .setAuStatus(new AuStatus(mover, mau));
    CuBase cb = new CuBase(mover, task);
    cb.buildCompatMap(cu);
    return cb;
  }

  List<Integer> mappedVersions(CuBase cb) {
    List<Integer> res = new ArrayList<Integer>();
    for (CachedUrl cu : cb.mappedCus.get(URL)) {
      res.add(cu.getVersion());
      AuUtil.safeRelease(cu);
    }
    return res;
  }

  // Leaf URLs under prefix, listed as CachedUrlSet iteration lists them
  List<String> nodeUrls(String prefix) {
    CachedUrlSet cus =
      mau.makeCachedUrlSet(new RangeCachedUrlSetSpec(prefix));
    List<String> res = new ArrayList<String>();
    for (Iterator<CachedUrlSetNode> it = cus.contentHashIterator();
         it.hasNext(); ) {
      CachedUrlSetNode cusn = it.next();
      if (cusn.isLeaf()) {
        res.add(cusn.getUrl());
      }
    }
    return res;
  }

  List<String> errors(CuBase cb) {
    return cb.task.getAuStatus().getErrors();
  }

  public void testHealthyNode() throws Exception {
    createVersions(3);
    CuBase cb = buildCompatMap();
    assertEquals(ListUtil.list(3, 2, 1), mappedVersions(cb));
    assertEmpty(errors(cb));
  }

  // Without the repair the versions were [1, 2, 1] (version 0 skipped),
  // so the copy of the second version 1 failed with a 409 from V2
  public void testDuplicateVersionNumberRepaired() throws Exception {
    RepositoryNode node = createVersions(3);
    TestRepositoryNodeImpl.makeDuplicateVersionState(TestRepositoryNodeImpl.getContentDir(node));
    CuBase cb = buildCompatMap();
    assertEquals(ListUtil.list(3, 2, 1), mappedVersions(cb));
    assertEmpty(errors(cb));
  }

  public void testUnusableCurrentPropsRepaired() throws Exception {
    RepositoryNode node = createVersions(3);
    File contentDir = TestRepositoryNodeImpl.getContentDir(node);
    TestRepositoryNodeImpl.zeroFile(new File(contentDir, "current.props"));
    CuBase cb = buildCompatMap();
    assertEquals(ListUtil.list(2, 1), mappedVersions(cb));
    assertEmpty(errors(cb));
  }

  // A version whose props were lost isn't copied, and is reported as a
  // migration error (as any version whose props can't be read is)
  public void testVersionWithZeroedPropsNotCopied() throws Exception {
    RepositoryNode node = createVersions(3);
    File contentDir = TestRepositoryNodeImpl.getContentDir(node);
    TestRepositoryNodeImpl.zeroFile(new File(contentDir, "1.props"));
    CuBase cb = buildCompatMap();
    assertEquals(ListUtil.list(3, 2), mappedVersions(cb));
    assertEquals(1, errors(cb).size());
    assertMatchesRE("Couldn't read props for .*v=1", errors(cb).get(0));
    assertTrue(new File(contentDir, "1.ERROR").exists());

    // Not listed, so not reported, the next time
    cb = buildCompatMap();
    assertEquals(ListUtil.list(3, 2), mappedVersions(cb));
    assertEmpty(errors(cb));
  }

  // A node deactivated by a failed read of its missing 'current' is
  // reactivated and repaired, so the migrator finds and copies it
  public void testDeactivatedLostCurrentRepaired() throws Exception {
    RepositoryNodeImpl node = (RepositoryNodeImpl)createVersions(3);
    TestRepositoryNodeImpl.makeLostCurrentState(
      TestRepositoryNodeImpl.getContentDir(node));
    TestRepositoryNodeImpl.deactivateWithoutCurrent(node);
    TestRepositoryNodeImpl.clearNodeCache(repo);
    // The migrator iterates the AU's CachedUrlSet, whose node listing
    // leaves out inactive leaves
    assertEquals(ListUtil.list(URL), nodeUrls("http://www.example.com/testDir"));
    CuBase cb = buildCompatMap();
    assertEquals(ListUtil.list(2, 1), mappedVersions(cb));
    assertEmpty(errors(cb));
  }

  static final String QURL = "http://www.example.com/testDir/foo?a=b";
  static final String QURL_SLASH = QURL + "/";
  static final String PATH_SLASH_QURL =
    "http://www.example.com/testDir/foo/?a=b";

  // Store as the crawler does after fetching url, if it was redirected to
  // fetchUrl (or null).  redirectUrls are the names, other than url, under
  // which to store, null if none.
  void crawl(String url, String fetchUrl, List<String> redirectUrls,
             String content) throws Exception {
    CIProperties props = new CIProperties();
    if (fetchUrl != null) {
      props.setProperty(CachedUrl.PROPERTY_REDIRECTED_TO, fetchUrl);
      props.setProperty(CachedUrl.PROPERTY_CONTENT_URL, fetchUrl);
      if (redirectUrls != null) {
        props.setProperty(CachedUrl.PROPERTY_ORIG_URL, url);
      }
    }
    DefaultUrlCacher uc =
      new DefaultUrlCacher(mau, new UrlData(new StringInputStream(content),
                                            props, url));
    if (fetchUrl != null) {
      uc.setFetchUrl(fetchUrl);
    }
    if (redirectUrls != null) {
      uc.setRedirectUrls(redirectUrls);
    }
    uc.storeContent();
  }

  // Return {v2 name -> versions} for the node
  Map<String,List<Integer>> mappedNames(String url) {
    CachedUrl cu = mau.makeCachedUrl(url);
    MigrationTask task = MigrationTask.copyCuVersions(mover, mau, cu)
      .setAuStatus(new AuStatus(mover, mau));
    CuBase cb = new CuBase(mover, task);
    cb.buildCompatMap(cu);
    assertEmpty(errors(cb));
    Map<String,List<Integer>> res = new HashMap<String,List<Integer>>();
    for (String v2Url : cb.mappedCus.keySet()) {
      List<Integer> vers = new ArrayList<Integer>();
      for (CachedUrl ver : cb.mappedCus.get(v2Url)) {
        assertEquals(v2Url, ver.getUrl());
        vers.add(ver.getVersion());
        AuUtil.safeRelease(ver);
      }
      res.put(v2Url, vers);
    }
    return res;
  }

  public void testNoSlash() throws Exception {
    crawl(QURL, null, null, "c1");
    assertEquals(MapUtil.map(QURL, ListUtil.list(1)), mappedNames(QURL));
  }

  public void testSlashOnly() throws Exception {
    for (String url : new String[] {URL, QURL}) {
      crawl(url + "/", null, null, "c1");
      crawl(url + "/", null, null, "c2");
      assertEquals(MapUtil.map(url + "/", ListUtil.list(2, 1)),
                   mappedNames(url));
    }
  }

  public void testRedirectToSlash() throws Exception {
    for (String url : new String[] {URL, QURL}) {
      crawl(url, url + "/", null, "c1");
      assertEquals(MapUtil.map(url, ListUtil.list(1),
                               url + "/", ListUtil.list(1)),
                   mappedNames(url));
    }
  }

  // The crawler used to store both names of a "foo?a=b" -> "foo?a=b/"
  // redirect, in the same node, leaving no redirected-to property
  public void testOldCrawlRedirectToQuerySlash() throws Exception {
    crawl(QURL, QURL_SLASH, ListUtil.list(QURL_SLASH), "c1");
    CachedUrl cu = mau.makeCachedUrl(QURL);
    CIProperties props = cu.getProperties();
    assertEquals(QURL_SLASH, props.getProperty(CachedUrl.PROPERTY_NODE_URL));
    assertNull(props.getProperty(CachedUrl.PROPERTY_REDIRECTED_TO));
    AuUtil.safeRelease(cu);

    assertEquals(MapUtil.map(QURL, ListUtil.list(1),
                             QURL_SLASH, ListUtil.list(1)),
                 mappedNames(QURL));
    // then collected directly as foo?a=b/
    crawl(QURL_SLASH, null, null, "c2");
    assertEquals(MapUtil.map(QURL, ListUtil.list(1),
                             QURL_SLASH, ListUtil.list(2, 1)),
                 mappedNames(QURL));
  }

  // The crawler used not to store the target of a "foo?a=b" -> "foo/?a=b"
  // redirect, though it's a different node
  public void testOldCrawlRedirectToPathSlash() throws Exception {
    crawl(QURL, PATH_SLASH_QURL, null, "c1");
    assertNull(repo.getNode(PATH_SLASH_QURL));
    assertEquals(MapUtil.map(QURL, ListUtil.list(1),
                             PATH_SLASH_QURL, ListUtil.list(1)),
                 mappedNames(QURL));
    // If the target was also collected, it's copied only from its own node
    crawl(PATH_SLASH_QURL, null, null, "c2");
    assertEquals(MapUtil.map(QURL, ListUtil.list(1)), mappedNames(QURL));
    assertEquals(MapUtil.map(PATH_SLASH_QURL, ListUtil.list(1)),
                 mappedNames(PATH_SLASH_QURL));
  }

  // Nothing is in this AU's crawl rules, so this also tests that a target
  // that's no longer in the crawl rules isn't copied twice
  public void testRedirectToPathSlash() throws Exception {
    assertFalse(mau.shouldBeCached(PATH_SLASH_QURL));
    crawl(QURL, PATH_SLASH_QURL, ListUtil.list(PATH_SLASH_QURL), "c1");
    assertEquals(MapUtil.map(QURL, ListUtil.list(1)), mappedNames(QURL));
    assertEquals(MapUtil.map(PATH_SLASH_QURL, ListUtil.list(1)),
                 mappedNames(PATH_SLASH_QURL));
  }

  public void testUnrelatedRedirect() throws Exception {
    String other = "http://www.example.com/testDir/foo/?a=c";
    crawl(QURL, other, null, "c1");
    assertEquals(MapUtil.map(QURL, ListUtil.list(1)), mappedNames(QURL));
  }

  void setIncludedOnly(boolean val) {
    ConfigurationUtil.addFromArgs(V2AuMover.V2_PARAM_INCLUDED_ONLY, "" + val);
    Configuration config = ConfigManager.getCurrentConfig();
    mover.setConfig(config, ConfigManager.EMPTY_CONFIGURATION,
                    config.differences(null));
    assertEquals(val, mover.isIncludedOnly());
  }

  // With includedOnly, a redirect target is copied from the redirecting
  // node only if the target is itself in the crawl rules
  public void testIncludedOnlyRedirect() throws Exception {
    String[][] redirs = {
      {URL, URL + "/"},
      {QURL, QURL_SLASH},
      {QURL + "c", PATH_SLASH_QURL + "c"},
    };
    for (String[] redir : redirs) {
      String from = redir[0];
      String to = redir[1];
      crawl(from, to, null, "c1");
      mau.addUrlToBeCached(from);
      Map both = MapUtil.map(from, ListUtil.list(1), to, ListUtil.list(1));

      setIncludedOnly(false);
      assertEquals(both, mappedNames(from));
      setIncludedOnly(true);
      assertEquals(MapUtil.map(from, ListUtil.list(1)), mappedNames(from));
      mau.addUrlToBeCached(to);
      assertEquals(both, mappedNames(from));
    }
  }

  public void testIncludedOnlySlashOnly() throws Exception {
    setIncludedOnly(true);
    crawl(QURL_SLASH, null, null, "c1");
    mau.addUrlToBeCached(QURL);
    assertEquals(MapUtil.map(), mappedNames(QURL));
    mau.addUrlToBeCached(QURL_SLASH);
    assertEquals(MapUtil.map(QURL_SLASH, ListUtil.list(1)),
                 mappedNames(QURL));
  }

  // A target with its own, excluded, content mustn't be copied from the
  // redirecting node
  public void testIncludedOnlyExcludedTargetWithContent() throws Exception {
    setIncludedOnly(true);
    crawl(QURL, PATH_SLASH_QURL, null, "c1");
    crawl(PATH_SLASH_QURL, null, null, "c2");
    mau.addUrlToBeCached(QURL);
    assertEquals(MapUtil.map(QURL, ListUtil.list(1)), mappedNames(QURL));
  }

  static class MyMockArchivalUnit extends MockArchivalUnit {
    public CachedUrlSet makeCachedUrlSet(CachedUrlSetSpec cuss) {
      return new BaseCachedUrlSet(this, cuss);
    }

    public CachedUrl makeCachedUrl(String url) {
      return new BaseCachedUrl(this, url);
    }
  }
}
