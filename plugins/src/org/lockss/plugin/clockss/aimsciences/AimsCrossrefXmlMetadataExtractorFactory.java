/*

Copyright (c) 2000-2023, Board of Trustees of Leland Stanford Jr. University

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

package org.lockss.plugin.clockss.aimsciences;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.xml.sax.SAXException;

import org.apache.commons.io.FilenameUtils;
import org.apache.commons.lang.StringUtils;
import org.lockss.util.*;
import org.lockss.daemon.*;
import org.lockss.extractor.*;

import org.lockss.plugin.CachedUrl;
import org.lockss.plugin.clockss.CrossRefSchemaHelper;
import org.lockss.plugin.clockss.SourceXmlMetadataExtractorFactory;
import org.lockss.plugin.clockss.SourceXmlSchemaHelper;



/*
 * An extractor for an XML file using the schmea for delivering data to CrossRef
 * <doi_batch
 *   <head>...</head>
 *   <body>
 *     <journal>
 *        <journal_issue
 *           <journal_article
 */

public class AimsCrossrefXmlMetadataExtractorFactory extends SourceXmlMetadataExtractorFactory {
  private static final Logger log = Logger.getLogger(AimsCrossrefXmlMetadataExtractorFactory.class);

  // Grep-able tag for the temporary diagnostic logging, e.g.
  //   grep "AIMS-MDX" daemon.log
  private static final String DIAG = "AIMS-MDX: ";

  private static SourceXmlSchemaHelper AimsCRPublishingHelper = null;
  private static final String AIMS_PUBLISHER = "American Institute of Mathematical Sciences";

  @Override
  public FileMetadataExtractor createFileMetadataExtractor(MetadataTarget target,
      String contentType)
          throws PluginException {
    return new AimsCRXmlMetadataExtractor();
  }

  public class AimsCRXmlMetadataExtractor extends SourceXmlMetadataExtractor {

    @Override
    protected SourceXmlSchemaHelper setUpSchema(CachedUrl cu) {
      // DIAGNOSTIC: record every XML file handed to this extractor, and flag
      // any whose filename is not a known CrossRef deposit file. Both
      // *crossref.xml and *PorticoArchive.xml (e.g. AMC-2020-V14-3-PorticoArchive.xml)
      // use the CrossRef doi_batch schema.
      String url = cu.getUrl();
      String fname = FilenameUtils.getName(url);
      if (fname == null || !fname.toLowerCase().matches(".*(crossref|porticoarchive)\\.xml")) {
        log.debug3(DIAG + "NON-CROSSREF file sent to CrossRef extractor: " + url);
      } else {
        log.debug3(DIAG + "parsing " + url);
      }

      // Once you have it, just keep returning the same one. It won't change.
      if (AimsCRPublishingHelper == null) {
          AimsCRPublishingHelper = new CrossRefSchemaHelper();
      }
      return AimsCRPublishingHelper;
    }

    /*
     * Parse-failure logging. The parent's handlers log the exception but not
     * the file, and setUpSchema() above is only reached AFTER the document
     * tree is built, so a file that fails to parse never logs "parsing <url>".
     * These overrides add the file URL. Kept at siteWarning (same level the
     * parent already uses) so a broken file is visible without debug3.
     */
    @Override
    protected void handleSAXException(CachedUrl cu, Emitter emitter, SAXException ex) {
      log.siteWarning(DIAG + "PARSE FAILED (SAX) for " + cu.getUrl(), ex);
    }

    @Override
    protected void handleIOException(CachedUrl cu, Emitter emitter, IOException ex) {
      log.siteWarning(DIAG + "PARSE FAILED (IO) for " + cu.getUrl(), ex);
    }

    /*
     * Called once per XML file after a successful parse, with every record
     * found. Logs files that parsed but matched no
     * /doi_batch/body/journal/journal_article records.
     */
    @Override
    protected Collection<ArticleMetadata> modifyAMList(SourceXmlSchemaHelper helper,
        CachedUrl cu, List<ArticleMetadata> allAMs) {
      int n = (allAMs == null) ? 0 : allAMs.size();
      if (n == 0) {
        log.debug3(DIAG + "0 records extracted from " + cu.getUrl());
      } else {
        log.debug3(DIAG + n + " records extracted from " + cu.getUrl());
      }
      return super.modifyAMList(helper, cu, allAMs);
    }

    /*
     * Logs records that are dropped because none of the candidate PDF names
     * exist in the AU (the parent only logs this without file or DOI).
     */
    @Override
    protected boolean preEmitCheck(SourceXmlSchemaHelper helper,
        CachedUrl cu, ArticleMetadata thisAM) {
      boolean found = super.preEmitCheck(helper, cu, thisAM);
      if (!found) {
        log.debug3(DIAG + "no PDF found, record dropped | xml=" + cu.getUrl()
            + " | doi=" + thisAM.getRaw(helper.getFilenameXPathKey()));
      }
      return found;
    }



    /* In this case, the filename is found using the doi as directory levels to "paper.pdf"
     * so in foo.zip with a doi of '10.3934/proc.2015.0085" defined in
     * foo.zip!/crossref.xml
     *     foo.zip!/10.3934/proc.2015.0085/paper.pdf
     * but we've also seen this variation
     *     foo.zip!/proc.2015.0085.pdf
     * which is at the same level as the crossref.xml and uses the 2nd part of the doi as filename
     *
     * 2018 the file naming changed completely.
     * Now the PDF filename is
     * doi_first/JID.YEAR.ISSUE.FIRSTPAGE/Paper.pdf
     *
     */
    @Override
    protected List<String> getFilenamesAssociatedWithRecord(SourceXmlSchemaHelper helper, CachedUrl cu,
        ArticleMetadata oneAM) {

      String cuBase = FilenameUtils.getFullPath(cu.getUrl());
      String doiValue = oneAM.getRaw(helper.getFilenameXPathKey());
      String doiSecond = StringUtils.substringAfter(doiValue, "/");
      String doiFirst = StringUtils.substringBefore(doiValue, "/");
      //2017 options
      String pdfName = cuBase + doiValue + "/paper.pdf";
      String altName = cuBase + doiSecond + ".pdf";
      //2018 options
      String pubJID = oneAM.getRaw(CrossRefSchemaHelper.pub_abbrev);
      String pubYear = oneAM.getRaw(CrossRefSchemaHelper.pub_year);
      String pubIssue = oneAM.getRaw(CrossRefSchemaHelper.pub_issue);
      String artPage = oneAM.getRaw(CrossRefSchemaHelper.art_sp);

      // DIAGNOSTIC: the original NPE (line 114) was pubJID.toLowerCase()
      // when the record has no <abbrev_title>. Log exactly which file/record
      // is missing the values, then continue instead of killing the reindex.
      if (pubJID == null || doiValue == null || pubYear == null
          || pubIssue == null || artPage == null) {
        log.debug3(DIAG + "record with missing fields in " + cu.getUrl()
            + " | doi=" + doiValue
            + " | pub_abbrev=" + pubJID
            + " | pub_year=" + pubYear
            + " | pub_issue=" + pubIssue
            + " | art_sp=" + artPage
            + " | rawKeys=" + oneAM.rawKeySet());
      }

      String pubJIDAlt = (pubJID == null) ? null : pubJID.toLowerCase();
      String pubJIDAlt2 = (pubJID == null) ? null : pubJID.toUpperCase();

      log.debug3("looking for: pubIssue = " + pubIssue);

      /*
      MINE is a special case, since all the PDF start page is "1", so the publisher make a work-around and organize the content
      like this:
      Structure is:
        directory:
            xml file
                sub_directory_1:
                    PDF file_1
                sub_directory_2:
                    PDF file_2

       PDF like these:
        aimsciences-released/2024_01/MINE-5-1-January2023.zip!/MINE-5-1-January2023/10.3934/MINE.2023.1.1/Paper.pdf
        aimsciences-released/2024_01/MINE-5-2-April2023.zip!/MINE-5-2-April2023/10.3934/MINE.2023.2.1/Paper.pdf
       */

      List<String> returnList = new ArrayList<String>();

      returnList.add(pdfName);
      returnList.add(altName);

      // 2018-style names need the journal abbreviation; skip them if absent
      if (pubJID == null) {
        log.debug3(DIAG + "no pub_abbrev, only 2017-style PDF names tried for doi="
            + doiValue + " in " + cu.getUrl() + " -> " + pdfName + " , " + altName);
        return returnList;
      }

      String name2018WithDoi = cuBase + doiFirst + "/" + pubJID + "." + pubYear + "." + pubIssue + "." + artPage + "/Paper.pdf";
      String name2018AltWithDoi = cuBase + doiFirst + "/" + pubJIDAlt + "." + pubYear + "." + pubIssue + "." + artPage + "/Paper.pdf";
      String name2018AltWithDoi2 = cuBase + doiFirst + "/" + pubJIDAlt2 + "." + pubYear + "." + pubIssue + "." + artPage + "/Paper.pdf";

      String name2018Alt2WithDoi = cuBase + doiFirst + "/" + pubJID + "." + pubYear + "." + pubIssue + "." + artPage + "/paper.pdf";
      String name2018Alt3WithDoi = cuBase + doiFirst + "/" + pubJIDAlt + "." + pubYear + "." + pubIssue + "." + artPage + "/paper.pdf";
      String name2018Alt3WithDoi2 = cuBase + doiFirst + "/" + pubJIDAlt2 + "." + pubYear + "." + pubIssue + "." + artPage + "/paper.pdf";

      // Flat layout: PDF sits next to the XML, e.g.
      //   AMC-2020-V14-3.zip!/AMC-2020-V14-3-PorticoArchive.xml
      //   AMC-2020-V14-3.zip!/AMC.2020.3.397.pdf
      // cuBase already ends in "/", so no extra separator here (the old
      // cuBase + "/" produced "zip!//AMC...pdf").
      String name2018 = cuBase + pubJID + "." + pubYear + "." + pubIssue + "." + artPage + ".pdf";
      String name2018Alt = cuBase + pubJIDAlt + "." + pubYear + "." + pubIssue + "." + artPage + ".pdf";
      String name2018AltUpper = cuBase + pubJIDAlt2 + "." + pubYear + "." + pubIssue + "." + artPage + ".pdf";

      log.debug3("looking for: " + pdfName + " or " + altName + " or " + name2018 + " or "
              + name2018Alt + " or " + name2018AltUpper);

      log.debug3("adding name2018WithDoi = " + name2018WithDoi + ", name2018Alt2WithDoi = " + name2018Alt2WithDoi);

      returnList.add(name2018WithDoi);
      returnList.add(name2018AltWithDoi);
      returnList.add(name2018AltWithDoi2);
      returnList.add(name2018Alt2WithDoi);
      returnList.add(name2018Alt3WithDoi);
      returnList.add(name2018Alt3WithDoi2);

      returnList.add(name2018);
      returnList.add(name2018Alt);
      returnList.add(name2018AltUpper);


      return returnList;
    }

    @Override
    protected void postCookProcess(SourceXmlSchemaHelper schemaHelper,
        CachedUrl cu, ArticleMetadata thisAM) {

      log.debug3("in AIMS postCookProcess");
      String pname = thisAM.get(MetadataField.FIELD_PUBLISHER);
      if (!(AIMS_PUBLISHER.equals(pname))) {
    	  	// the CrossRef schema helper cooks this so be sure
            thisAM.replace(MetadataField.FIELD_PUBLISHER,AIMS_PUBLISHER);
      }

      String originalUrl = thisAM.get(MetadataField.FIELD_ACCESS_URL);

      log.debug3("access_url === " + originalUrl);

      // DIAGNOSTIC: guard against the next NPE in this method
      if (originalUrl == null) {
        log.debug3(DIAG + "null access_url for record in " + cu.getUrl()
            + " | doi=" + thisAM.get(MetadataField.FIELD_DOI));
        return;
      }

      if (originalUrl.contains("aimsciences-released/2024_01/MINE")) {

        String article_title = thisAM.get(MetadataField.FIELD_ARTICLE_TITLE);

        if (article_title == null) {
          log.debug3(DIAG + "MINE record with no article title in " + cu.getUrl()
              + " | access_url=" + originalUrl);
          return;
        }

        String newAccessUrl = null;

        if (article_title.length() > 50) {
          newAccessUrl = originalUrl + "?unique_record_id=" + URLEncoder.encode(article_title.substring(0, 50));
        } else {
          newAccessUrl = originalUrl + "?unique_record_id=" + URLEncoder.encode(article_title);
        }

        log.debug3("access_url === " + originalUrl + ", newAccessUrl =" + newAccessUrl);

        thisAM.replace(MetadataField.FIELD_ACCESS_URL, newAccessUrl);
      }

    }
  }
}
