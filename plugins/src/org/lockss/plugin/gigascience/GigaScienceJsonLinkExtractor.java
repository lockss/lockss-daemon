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

import org.lockss.extractor.LinkExtractor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.lockss.daemon.ConfigParamDescr;
import org.lockss.daemon.PluginException;
import org.lockss.plugin.ArchivalUnit;
import org.lockss.util.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.util.Scanner;

public class GigaScienceJsonLinkExtractor implements LinkExtractor{

  public static final Logger log = Logger.getLogger(GigaScienceJsonLinkExtractor.class);

  public GigaScienceJsonLinkExtractor() {
    log.debug3("GigaScienceJsonLinkExtractor is called");
  }


  @Override
  public void extractUrls(ArchivalUnit au, InputStream in, String encoding, String srcUrl, Callback cb) throws IOException, PluginException {

    log.debug3("Parsing " + srcUrl);

    if (in == null) {
      throw new IllegalArgumentException("Called with null InputStream");
    }
    if (cb == null) {
      throw new IllegalArgumentException("Called with null callback");
    }

    ObjectMapper objectMapper = new ObjectMapper();
    JsonNode rootNode = null;
    Scanner scanner = new Scanner(in);

    try {
      scanner.useDelimiter("\\A");
      String inputString = scanner.hasNext() ? scanner.next() : "";

      log.debug3("srcUrl = " + srcUrl + ", encoding = " + encoding + ", input = " + inputString);

      rootNode = objectMapper.readTree(inputString);

      // Check if the JSON response matches the criteria
      if (rootNode.isObject() && !rootNode.fields().hasNext()) {
        log.debug3("JSON response is an empty JSON object, srcUrl = " + srcUrl);
      } else if (rootNode.has("error") && rootNode.get("error").isTextual() && rootNode.get("error").asText().equals("Not found")) {
        log.debug3("JSON response Contains error: Not found , srcUrl = " + srcUrl);
      } else {

        JsonNode dataNode = rootNode.get("data");
        int i = 0;
        for (JsonNode node : dataNode) {
          i = i + 1;
          log.debug3("node is " + node.toString());
          String datasetID = node.asText();
          int slashIndex = datasetID.indexOf('/');
          cb.foundLink(datasetID.substring(slashIndex+1));
        }

      }
    } catch (IOException e) {
      log.error("IOException occurred while reading input stream: " + e.getMessage());
    } finally {
      // Close the scanner
      scanner.close();
    }
  }
}
