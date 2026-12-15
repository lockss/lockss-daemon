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

import org.lockss.daemon.PluginException;
import org.lockss.extractor.*;
import org.lockss.plugin.CachedUrl;
import org.lockss.plugin.AuUtil;

import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import org.apache.commons.collections.MultiMap;
import org.apache.commons.collections.map.MultiValueMap;
import org.apache.commons.io.FilenameUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ValueNode;
import org.lockss.util.Logger;

public class GigaScienceJsonMetadataExtractorFactory implements FileMetadataExtractorFactory{
    static Logger log = Logger.getLogger(GigaScienceJsonMetadataExtractorFactory.class);

    @Override
    public FileMetadataExtractor createFileMetadataExtractor(MetadataTarget target, String contentType)
        throws PluginException{
            return new GigaScienceJsonMetadataExtractor();
    }
    
    public static class GigaScienceJsonMetadataExtractor implements FileMetadataExtractor{
        private ArticleMetadata am;
        private String currentTag;
        private StringBuilder currentValue;

        static MultiMap jsonPathToMetadataField = new MultiValueMap();

        static {
            jsonPathToMetadataField.put("data.dataset.publisher", MetadataField.FIELD_PUBLISHER);
            jsonPathToMetadataField.put("data.dataset.title", MetadataField.FIELD_ARTICLE_TITLE);
            jsonPathToMetadataField.put("data.dataset.publication_date", MetadataField.FIELD_DATE);
            jsonPathToMetadataField.put("data.dataset.doi", MetadataField.FIELD_DOI);
            jsonPathToMetadataField.put("data.dataset.author", MetadataField.FIELD_AUTHOR);
        }

        static String stripBrackets(String value) {
            if (value.matches("\\[.*\\]")) {
                return value.substring(1, value.length() - 1);
            }
            return value;
        }

        static void processKeys (String currentPath,
                JsonNode jsonNode,
                Map < String, String > map,
                List < Integer > suffix){
            if (jsonNode.isObject()) {
                ObjectNode objectNode = (ObjectNode) jsonNode;
                Iterator<Map.Entry<String, JsonNode>> iter = objectNode.fields();
                String pathPrefix = currentPath.isEmpty() ? "" : currentPath + ".";

                while (iter.hasNext()) {
                    Map.Entry<String, JsonNode> entry = iter.next();
                    processKeys(pathPrefix + entry.getKey(), entry.getValue(), map, suffix);
                }
            } else if (jsonNode.isArray()) {
                ArrayNode arrayNode = (ArrayNode) jsonNode;

                for (int i = 0; i < arrayNode.size(); i++) {
                    processKeys(currentPath, arrayNode.get(i), map, suffix);
                }

            } else if (jsonNode.isValueNode()) {
                ValueNode valueNode = (ValueNode) jsonNode;
                if (map.containsKey(currentPath)) {
                    String oldValues = stripBrackets(map.get(currentPath));
                    map.put(
                        currentPath,
                        "[" + oldValues + ", " + valueNode.asText() + "]"
                    );
                } else {
                map.put(currentPath, valueNode.asText());
                }
            }
        }

        @Override
        public void extract (MetadataTarget target,
                CachedUrl cu,
                Emitter emitter)
            throws IOException, PluginException {

            am = new ArticleMetadata();

            String eissn = null;

            ObjectMapper objectMapper = new ObjectMapper();
            JsonNode rootNode = null;
            try (Reader reader = cu.openForReading()) {
                rootNode = objectMapper.readTree(reader);
            }

            Map<String, String> map = new HashMap<>();
            // add all json keys to a map
            processKeys("", rootNode, map, new ArrayList<>());

            for (Map.Entry<String, String> entry : map.entrySet()) {
                String key = entry.getKey();
                String value = entry.getValue();

                am.putRaw(key, value);
            }
            
            am.put(MetadataField.FIELD_ARTICLE_TYPE, MetadataField.ARTICLE_TYPE_FILE);
            am.put(MetadataField.FIELD_PUBLICATION_TYPE, MetadataField.PUBLICATION_TYPE_FILE);

            Map<String, String> FILE_MAP = new HashMap<String,String>();

            //default is "file"
            FILE_MAP.put("FileType", MetadataField.ARTICLE_TYPE_FILE);
            // default is base filename
            FILE_MAP.put("FileIdentifier", getFileIdentifier(cu));
            FILE_MAP.put("FileSizeBytes", getFileSize(cu));
            FILE_MAP.put("FileMime", getFileMime(cu));
            am.putRaw(MetadataField.FIELD_MD_MAP.getKey(), FILE_MAP);
            
            am.cook(jsonPathToMetadataField);

            emitter.emitMetadata(cu, am);
        }

        protected String getFileIdentifier(CachedUrl cu) {
            return FilenameUtils.getBaseName(cu.getUrl());
        }

        protected String getFileSize(CachedUrl cu) {
            long content_size = cu.getContentSize();
            return Long.toString(content_size);
        }
        
        protected String getFileMime(CachedUrl cu) {
            String content_mime = cu.getContentType();
            // needed after the getContentType
            AuUtil.safeRelease(cu);
            return content_mime;
        }
    }
}
