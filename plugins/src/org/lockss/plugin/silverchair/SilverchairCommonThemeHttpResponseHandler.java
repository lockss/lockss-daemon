/*
 *
 *  * $Id: Template.jav,v 1.2 2005/10/07 23:46:50 clairetg Exp $
 *
 *
 *
 * Copyright (c) 2026 Board of Trustees of Leland Stanford Jr. University,
 * all rights reserved.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT.  IN NO EVENT SHALL
 * STANFORD UNIVERSITY BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
 * WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR
 * IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 *
 * Except as contained in this notice, the name of Stanford University shall not
 * be used in advertising or otherwise to promote the sale, use or other dealings
 * in this Software without prior written authorization from Stanford University.
 *
 * /
 */

package org.lockss.plugin.silverchair;

import java.util.regex.Pattern;

/**
 * Response handler for SilverchairCommonThemePlugin.
 *
 * A 403 at the theme image below should not fail the crawl, e.g.
 * https://aap2.silverchair-cdn.com/Themes/Client/app/img/split-view_figures-tables.svg
 * All other 403s keep the base behaviour (retry, then fail).
 */
public class SilverchairCommonThemeHttpResponseHandler extends BaseScHtmlHttpResponseHandler {

  protected static final Pattern NON_FATAL_PAT =
      Pattern.compile("/Themes/Client/app/img/split-view_figures-tables\\.svg$");

  @Override
  protected Pattern getNonFatalPattern() {
    return NON_FATAL_PAT;
  }

}
