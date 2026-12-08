package org.lockss.plugin.silverchair.geoscienceworld.seg;

import java.io.IOException;

import org.apache.commons.collections.MultiMap;
import org.apache.commons.collections.map.MultiValueMap;
import org.lockss.daemon.PluginException;
import org.lockss.extractor.*;
import org.lockss.plugin.ArchivalUnit;
import org.lockss.plugin.CachedUrl;

/*
 * Abstract landing page (proceedings-split) carries:
 *   citation_title, citation_conference_title, citation_author, citation_doi,
 *   citation_firstpage, citation_lastpage, citation_publication_date,
 *   citation_publisher, citation_pdf_url
 * e.g. https://pubs.geoscienceworld.org/segeab/proceedings-split/SEGEAB.44/1/6/724356
 *
 * Differences from SilverchairCommonThemeBooksHtmlMetadataExtractorFactory:
 *   - publication title comes from citation_conference_title, not the abstract's own title
 *   - publication type is proceedings, not book
 *   - start/end page mapped
 */
public class SEGAbstractsHtmlMetadataExtractorFactory implements FileMetadataExtractorFactory {

  protected static final MultiMap cookMap = new MultiValueMap();
  static {
    cookMap.put("citation_publisher", MetadataField.FIELD_PUBLISHER);
    cookMap.put("citation_doi", MetadataField.FIELD_DOI);
    cookMap.put("citation_title", MetadataField.FIELD_ARTICLE_TITLE);
    cookMap.put("citation_conference_title", MetadataField.FIELD_PUBLICATION_TITLE);
    cookMap.put("citation_date", MetadataField.FIELD_DATE);
    cookMap.put("citation_publication_date", MetadataField.FIELD_DATE);
    cookMap.put("citation_author", MetadataField.FIELD_AUTHOR);
    cookMap.put("citation_keyword", MetadataField.FIELD_KEYWORDS);
    cookMap.put("citation_firstpage", MetadataField.FIELD_START_PAGE);
    cookMap.put("citation_lastpage", MetadataField.FIELD_END_PAGE);
    cookMap.put("citation_pdf_url", MetadataField.FIELD_ACCESS_URL);
  }

  @Override
  public FileMetadataExtractor createFileMetadataExtractor(MetadataTarget target,
                                                           String contentType)
          throws PluginException {
    return new JsoupTagExtractor(contentType) {
      @Override
      public ArticleMetadata extract(MetadataTarget target, CachedUrl cu)
              throws IOException, PluginException {
        ArticleMetadata am = super.extract(target, cu);
        am.cook(cookMap);
        // Use the PDF as access URL only if we actually collected it; otherwise the landing page.
        String url = am.get(MetadataField.FIELD_ACCESS_URL);
        ArchivalUnit au = cu.getArchivalUnit();
        if (url == null || url.isEmpty() || !au.makeCachedUrl(url).hasContent()) {
          url = cu.getUrl();
        }
        am.replace(MetadataField.FIELD_ACCESS_URL, url);
        am.put(MetadataField.FIELD_PUBLICATION_TYPE, MetadataField.PUBLICATION_TYPE_PROCEEDINGS);
        return am;
      }
    };
  }
}
