/*

Copyright (c) 2000-2026, Board of Trustees of Leland Stanford Jr. University

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice,
this list of conditions and the following disclaimer.

2. Redistributions in binary form must reproduce the above copyright notice,
this list of conditions and the following disclaimer in the documentation
and/or other materials provided with the distribution.

3. Neither the name of the copyright holder nor the names of its contributors
may be used to endorse or promote products derived from this software without
specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE
ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE
LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR
CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF
SUBSTITUTE GOODS OR SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS
INTERRUPTION) HOWEVER CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN
CONTRACT, STRICT LIABILITY, OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE)
ARISING IN ANY WAY OUT OF THE USE OF THIS SOFTWARE, EVEN IF ADVISED OF THE
POSSIBILITY OF SUCH DAMAGE.

*/

package org.lockss.plugin.gigascience;

import org.lockss.plugin.*;
import org.lockss.util.*;
import org.lockss.util.urlconn.*;


public class GigaScienceHttpResponseHandler implements CacheResultHandler {
  
  protected static Logger log = Logger.getLogger("GigaScienceHttpResponseHandler");

  public void init(CacheResultMap crmap) {
    log.warning("Unexpected call to init()");
    throw new UnsupportedOperationException();
  }

  public CacheException handleResult(ArchivalUnit au,
                                     String url,
                                     int responseCode) {
    log.debug2(url);
    switch (responseCode) {
      case 500:
        log.debug2("500 error: "+url);
        // don't completely fail if unable to retrieve a dataset
        if (url.matches(".*/api/dataset\\?doi=\\d+$") || url.matches(".*/api/dataset\\?doi=\\d+&result=file$")
        || url.matches(".*/api/dataset\\?doi=\\d+&result=sample$") || url.matches(".*/api/dataset\\?doi=\\d+&result=dataset$")) {
          log.debug2("This link is a dead link exception (non-fatal)");
          return new CacheException.NoRetryDeadLinkException("500 Internal Server Error (non-fatal)");
        }
        return new CacheException.RetrySameUrlException("500 Internal Server Error");
      case 503:
        log.debug2("503 error: "+url);
        // retry "503 backend read error" and 503 Service Unavailable
        // as most will resolve eventually
        return new CacheException.RetryableNetworkException_3_30S();
      case 504:
        log.debug2("504 error (Gateway time-out):" + url);
        //some of the API calls hang because of how large the datasets are; retry if 504
        return new CacheException.RetryableNetworkException_5();
      default:
        log.debug2("default");
        throw new UnsupportedOperationException();
    }
  }

  public CacheException handleResult(ArchivalUnit au,
                                     String url,
                                     Exception ex) {
    log.warning("Unexpected call to handleResult(): AU " + au.getName() + "; URL " + url, ex);
    throw new UnsupportedOperationException();
  }
  
}
