package org.lockss.plugin.silverchair.geoscienceworld.seg;

import org.lockss.daemon.PluginException;
import org.lockss.extractor.ArticleMetadataExtractor;
import org.lockss.extractor.ArticleMetadataExtractorFactory;
import org.lockss.extractor.BaseArticleMetadataExtractor;
import org.lockss.extractor.MetadataTarget;
import org.lockss.plugin.ArchivalUnit;
import org.lockss.plugin.ArticleFiles;
import org.lockss.plugin.ArticleIteratorFactory;
import org.lockss.plugin.SubTreeArticleIteratorBuilder;
import org.lockss.util.Logger;

import java.util.Iterator;
import java.util.regex.Pattern;

public class SEGAbstractsArticleIteratorFactory implements ArticleIteratorFactory,
        ArticleMetadataExtractorFactory {

    /*
    Manifest: https://pubs.geoscienceworld.org/segeab/SEGEAB.44/conference/1
    One article per abstract landing page (split view), which carries the citation_* metadata:
      https://pubs.geoscienceworld.org/segeab/proceedings-split/SEGEAB.44/1/6/724356
    The PDF has its own id, so it cannot be derived from the landing page URL:
      https://pubs.geoscienceworld.org/segeab/proceedings-pdf/SEGEAB.44/1/6/7750480/image2025-4314912.1.pdf
    RIS citation is keyed by the landing page id and lives at the host root:
      https://pubs.geoscienceworld.org/Citation/Download?resourceId=724356&resourceType=3&citationFormat=0
    */

    private static final String ROOT_TEMPLATE = "\"%s\", base_url";
    private static final String PATTERN_TEMPLATE = "\"%s[^/]+/proceedings-split/\", base_url";

    // $1 = site (e.g. segeab), $2 = volume code/issue/first page/id, $3 = id
    private static final Pattern HTML_PATTERN = Pattern.compile(
            "/([^/]+)/proceedings-split/([^/]+/\\d+/[^/]+/(\\d+))$",
            Pattern.CASE_INSENSITIVE);
    private static final String HTML_REPLACEMENT = "/$1/proceedings-split/$2";
    private static final String CITATION_REPLACEMENT =
            "/Citation/Download?resourceId=$3&resourceType=3&citationFormat=0";

    protected static Logger getLog() {
        return Logger.getLogger(SEGAbstractsArticleIteratorFactory.class);
    }

    @Override
    public Iterator<ArticleFiles> createArticleIterator(ArchivalUnit au, MetadataTarget target)
            throws PluginException {

        SubTreeArticleIteratorBuilder builder = new SubTreeArticleIteratorBuilder(au);

        builder.setSpec(target,
                        ROOT_TEMPLATE,
                        PATTERN_TEMPLATE,
                        Pattern.CASE_INSENSITIVE);

        builder.addAspect(HTML_PATTERN,
                          HTML_REPLACEMENT,
                          ArticleFiles.ROLE_FULL_TEXT_HTML,
                          ArticleFiles.ROLE_ARTICLE_METADATA);

        builder.addAspect(CITATION_REPLACEMENT,
                          ArticleFiles.ROLE_CITATION_RIS);

        return builder.getSubTreeArticleIterator();
    }

    @Override
    public ArticleMetadataExtractor createArticleMetadataExtractor(MetadataTarget target)
            throws PluginException {
        return new BaseArticleMetadataExtractor(ArticleFiles.ROLE_ARTICLE_METADATA);
    }
}
