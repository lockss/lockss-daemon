/*

Copyright (c) 2026 Board of Trustees of Leland Stanford Jr. University,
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

package org.lockss.jetty;

import java.io.*;
import org.mortbay.http.*;
import org.mortbay.util.LineInput;

import org.lockss.plugin.CachedUrl;
import org.lockss.test.*;
import org.lockss.util.*;

public class TestLockssResourceHandler extends LockssTestCase {
  static final String URL = "http://www.example.com/foo";
  static final String QURL = URL + "?a=b";

  private LockssResourceHandler handler;

  public void setUp() throws Exception {
    super.setUp();
    handler = new LockssResourceHandler(getMockLockssDaemon());
  }

  /** Make a proxy request for reqUrl, served from a CU with the given
   * props.  Return the URL redirected to, or null if not redirected */
  String redirect(String reqUrl, String nodeUrl, String redirTo)
      throws Exception {
    final CIProperties props = new CIProperties();
    props.setProperty(CachedUrl.PROPERTY_NODE_URL, nodeUrl);
    if (redirTo != null) {
      props.setProperty(CachedUrl.PROPERTY_REDIRECTED_TO, redirTo);
    }
    CuUrlResource resource = new CuUrlResource() {
        public String getProperty(String name) {
          return props.getProperty(name);
        }
      };
    String hdr = "GET " + reqUrl + " HTTP/1.0\r\n\r\n";
    HttpRequest request = new HttpRequest();
    request.readHeader(new LineInput(new ByteArrayInputStream(hdr.getBytes("ISO-8859-1"))));
    HttpResponse response = new HttpResponse();
    boolean res = handler.handleLockssRedirect(request, response,
                                               request.getPath(), null,
                                               resource);
    assertEquals(res, request.isHandled());
    if (!res) {
      return null;
    }
    assertEquals(301, response.getStatus());
    return response.getField(HttpFields.__Location);
  }

  public void testNoRedirect() throws Exception {
    assertNull(redirect(URL, URL, null));
    assertNull(redirect(QURL, QURL, null));
    assertNull(redirect(URL + "/?a=b", URL + "/?a=b", null));
  }

  public void testRedirect() throws Exception {
    String to = "http://www.example.com/bar";
    assertEquals(to, redirect(URL, URL, to));
    assertEquals(to, redirect(QURL, QURL, to));
    assertEquals(to + "?c=d", redirect(QURL, QURL, to + "?c=d"));
    // redirects that only remove or change the query
    assertEquals(URL, redirect(QURL, QURL, URL));
    assertEquals(URL + "?c=d", redirect(QURL, QURL, URL + "?c=d"));
    assertEquals(URL + "/?a=b", redirect(QURL, QURL, URL + "/?a=b"));
  }

  // The node was collected by a redirect from "foo" to "foo/"
  public void testDirectoryRedirect() throws Exception {
    for (String url : new String[] {URL, QURL}) {
      assertEquals(url + "/", redirect(url, url, url + "/"));
      // must not redirect to itself
      assertNull(redirect(url + "/", url, url + "/"));
    }
  }

  // The node was collected as "foo/"
  public void testSlashOnlyNode() throws Exception {
    for (String url : new String[] {URL, QURL}) {
      assertEquals(url + "/", redirect(url, url + "/", null));
      assertNull(redirect(url + "/", url + "/", null));
    }
  }

  // Request URL was normalized to find the node
  public void testSlashOnlyNodeNormalizedRequest() throws Exception {
    assertEquals(URL + "/", redirect(QURL, URL + "/", null));
    assertNull(redirect(URL + "/?a=b", URL + "/", null));
  }
}
