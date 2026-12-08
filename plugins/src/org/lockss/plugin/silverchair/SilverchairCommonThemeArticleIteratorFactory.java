package org.lockss.plugin.silverchair;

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

import java.util.Arrays;
import java.util.Iterator;
import java.util.regex.Pattern;

import static java.util.regex.Pattern.compile;


public class SilverchairCommonThemeArticleIteratorFactory implements ArticleIteratorFactory,
        ArticleMetadataExtractorFactory {

    // Article and PDF patterns look like the following
    //https://pubs.geoscienceworld.org/gsa/geosphere/article/14/1/286/524169/Alteration-mass-analysis-and-magmatic-compositions
    //https://pubs.geoscienceworld.org/gsa/geosphere/article-pdf/14/1/286/4120162/286.pdf
    //https://pubs.geoscienceworld.org/gsa/geosphere/article-standard/14/6/2533/565887/pages/remote-access-information

    //https://portlandpress.com/biochemsoctrans/article/48/1/1/222098/Biomarkers-of-inflammation-and-the-etiology-of
    //https://portlandpress.com/biochemsoctrans/article-pdf/48/1/1/868576/bst-2019-0029c.pdf

    //https://rupress.org/jem/article/216/12/2689/132506/Modulation-of-the-fungal-mycobiome-is-regulated-by
    //https://rupress.org/jem/article-pdf/216/12/2689/1170997/jem_20182244.pdf

    //https://research.aota.org/ajot/article/74/1/7401090010p1/6652/Making-Functional-Cognition-a-Professional
    //https://research.aota.org/ajot/article/74/1/7401090010p1/6652/ajot/pages/authorguidelines
    //https://research.aota.org/ajot/article/74/1/7401090010p1/6652/ajot/pages/subscribe
    //https://research.aota.org/ajot/article/74/1/7401090010p1/ajot
    //https://research.aota.org/ajot/article/74/1/7401090010p1/contact-us

    //May/2026
    //https://pubs.geoscienceworld.org/seg/interpretation/article/14/1/B1/669191/Investigating-copper-molybdenum-polymetallic
    //https://pubs.geoscienceworld.org/seg/interpretation/article/14/1/B31/669196/Uncertainty-quantification-of-well-log-predictions
    //https://pubs.geoscienceworld.org/seg/interpretation/article/14/1/D1/669198/Characterization-of-seismic-patterns-of-cave
    //https://pubs.geoscienceworld.org/seg/interpretation/article/14/1/D19/669200/Hydrocarbon-source-correlation-and-multiphase
    //https://pubs.geoscienceworld.org/seg/interpretation/article/14/1/SA1/653738/Impact-of-in-situ-stress-perturbation-and-weak

    //July/2026
    //https://pubs.geoscienceworld.org/gsa/gsabulletin/article/135/1-2/104/613176/U-Th-He-chronology-Part-1-Data-uncertainty-and
    //https://pubs.geoscienceworld.org/gsa/gsabulletin/article/135/1-2/137/613175/U-Th-He-chronology-Part-2-Considerations-for
    //https://pubs.geoscienceworld.org/gsa/gsabulletin/article/135/1-2/162/613496/Geological-history-and-supercontinent-cycles-of
    //https://journals.biologists.com/jcs/article/s2-58/231/411/62765/Stolon-Formation-in-Certain-Species-of
    //https://journals.biologists.com/jcs/article/s2-58/231/447/62773/The-Effects-of-Hypertonic-Solutions-upon-the

    /*
    Silverchair confirmed in Jira ticket - SCS-77294, that we can use "article" only, since article-abstract
    and article-standard have been stopped around 05/2023.
     */


    private static String ROOT_TEMPLATE = "\"%s\", base_url";
    private static String PATTERN_TEMPLATE =  "\"%s([^/]+/)?%s/(article)/\", base_url, journal_id";

    // Capture the full article path, but enforce structure:
    // vol/issue/page/id must all be numeric, and slug must be the final segment
    // since we got doi as relative url as in <div class="comment">doi: <a class="link" href="10.1666/13-053" target="_blank">10.1666/13-053</a>.</div>
    private static Pattern HTML_PATTERN = Pattern.compile(
            "/article/([\\w-]+/[\\w%()-]+/[^/]+/\\d+)/([\\w][\\w-]*)$",
            Pattern.CASE_INSENSITIVE);
    // DOI-form URLs (older content, no volume in path), e.g.
    // https://online.ucpress.edu/representations/article/doi/10.2307/2902922/82567/Errata-Spenser-s-Ravishment-Rape-and-Rapture-in
    private static final Pattern DOI_HTML_PATTERN = Pattern.compile(
            "/article/(doi/10\\.\\d{4,}/[^/]+/\\d+)/([\\w][\\w-]*)$", Pattern.CASE_INSENSITIVE);


    private static String HTML_REPLACEMENT = "/article/$1/$2";
    private static String CITATION_REPLACEMENT = "/downloadcitation/$1?format=ris";

    protected static Logger getLog() {
        return Logger.getLogger(SilverchairCommonThemeArticleIteratorFactory.class);
    }
    
    @Override
    public Iterator<ArticleFiles> createArticleIterator(ArchivalUnit au, MetadataTarget target)
            throws PluginException {

        SubTreeArticleIteratorBuilder builder = new SubTreeArticleIteratorBuilder(au);

        builder.setSpec(target,
                        ROOT_TEMPLATE,
                        PATTERN_TEMPLATE,
                        Pattern.CASE_INSENSITIVE);

        // One aspect, two match patterns: volume-path URLs and DOI-form URLs.
        // Must stay a single aspect -- a separate, lower-priority DOI aspect defers to
        // this one (same replacement URL) and the DOI article is never emitted.
        builder.addAspect(  Arrays.asList(HTML_PATTERN, DOI_HTML_PATTERN),
                            Arrays.asList(HTML_REPLACEMENT, HTML_REPLACEMENT),
                            ArticleFiles.ROLE_FULL_TEXT_HTML,
                            ArticleFiles.ROLE_ARTICLE_METADATA);


        builder.addAspect(  CITATION_REPLACEMENT,
                            ArticleFiles.ROLE_CITATION);

        return builder.getSubTreeArticleIterator();
    }

    @Override
    public ArticleMetadataExtractor createArticleMetadataExtractor(MetadataTarget target) throws PluginException {
        return new BaseArticleMetadataExtractor(ArticleFiles.ROLE_ARTICLE_METADATA);
    }
}
