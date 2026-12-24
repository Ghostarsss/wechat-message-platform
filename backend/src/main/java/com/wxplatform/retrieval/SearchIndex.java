package com.wxplatform.retrieval;

import com.wxplatform.config.AppProperties;
import jakarta.annotation.PreDestroy;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.cjk.CJKAnalyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.util.QueryBuilder;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 本进程内的 Lucene 检索。这里只有检索字段，数据库才是准确来源，目录可随时删除重建。
 * 同一目录只能由一个进程写入。
 */
@Component
public class SearchIndex {

    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9]+(?:[-_./][A-Za-z0-9]+)*");

    /**
     * 查询范围，由服务端根据登录身份和目标群构造。
     *
     * @param groupId 只查这个群可用的内容；为 null 时必须明确是管理员的全部范围
     * @param types   来源类型，空集合表示全部
     */
    public record Scope(boolean everything, Long groupId, Set<String> types, Long fromMillis, Long untilMillis) {

        public static Scope group(long groupId) {
            return new Scope(false, groupId, Set.of(), null, null);
        }

        public static Scope admin(Set<String> types, Long from, Long until) {
            return new Scope(true, null, types, from, until);
        }
    }

    /** @param id 类型加编号，例如 MESSAGE:12 */
    public record Entry(String id, String type, Collection<Long> groups, String title, String body, Long millis,
                        String parent, float[] vector) {
    }

    private final Directory directory;
    private final Analyzer analyzer = new CJKAnalyzer();
    private final IndexWriter writer;
    private final SearcherManager searchers;

    public SearchIndex(AppProperties properties) throws IOException {
        if (properties.getIndexDir().equals("memory")) {
            directory = new ByteBuffersDirectory();
        } else {
            Path path = Path.of(properties.getIndexDir()).toAbsolutePath();
            Files.createDirectories(path);
            directory = FSDirectory.open(path);
        }
        writer = new IndexWriter(directory, new IndexWriterConfig(analyzer).setRAMBufferSizeMB(64));
        searchers = new SearcherManager(writer, null);
    }

    @PreDestroy
    void close() throws IOException {
        searchers.close();
        writer.close();
        directory.close();
    }

    public int size() {
        return writer.getDocStats().numDocs;
    }

    void put(Entry entry) throws IOException {
        Document document = new Document();
        document.add(new StringField("id", entry.id(), Field.Store.YES));
        document.add(new StringField("type", entry.type(), Field.Store.NO));
        if (entry.parent() != null) {
            document.add(new StringField("parent", entry.parent(), Field.Store.NO));
        }
        for (Long group : entry.groups()) {
            document.add(new StringField("group", Long.toString(group), Field.Store.NO));
        }
        String title = entry.title() == null ? "" : entry.title();
        document.add(new TextField("title", title, Field.Store.NO));
        document.add(new TextField("body", entry.body(), Field.Store.NO));
        for (String code : codes(title + " " + entry.body())) {
            document.add(new StringField("code", code, Field.Store.NO));
        }
        if (entry.millis() != null) {
            document.add(new LongPoint("time", entry.millis()));
        }
        if (entry.vector() != null) {
            document.add(new KnnFloatVectorField("vector", entry.vector(), VectorSimilarityFunction.COSINE));
        }
        writer.updateDocument(new Term("id", entry.id()), document);
    }

    void delete(String id) throws IOException {
        writer.deleteDocuments(new Term("id", id));
    }

    void deleteChildren(String parent) throws IOException {
        writer.deleteDocuments(new Term("parent", parent));
    }

    void clear() throws IOException {
        writer.deleteAll();
        commit();
    }

    /** 写盘后刷新，之后的查询才能看到变化。 */
    void commit() throws IOException {
        writer.commit();
        searchers.maybeRefreshBlocking();
    }

    /** 完整的编号，转小写。D12 与 D120 是两个不同的值。 */
    static Set<String> codes(String text) {
        Set<String> codes = new LinkedHashSet<>();
        Matcher matcher = CODE.matcher(text);
        while (matcher.find() && codes.size() < 500) {
            String code = matcher.group().toLowerCase();
            if (code.length() >= 2 && code.length() <= 64 && code.chars().anyMatch(Character::isDigit)) {
                codes.add(code);
            }
        }
        return codes;
    }

    List<String> keyword(Scope scope, String text, int limit) throws IOException {
        QueryBuilder builder = new QueryBuilder(analyzer);
        BooleanQuery.Builder words = new BooleanQuery.Builder();
        String query = text.length() > 500 ? text.substring(0, 500) : text;
        Query body = builder.createBooleanQuery("body", query, BooleanClause.Occur.SHOULD);
        Query title = builder.createBooleanQuery("title", query, BooleanClause.Occur.SHOULD);
        if (body != null) {
            words.add(body, BooleanClause.Occur.SHOULD);
        }
        if (title != null) {
            words.add(new BoostQuery(title, 1.5f), BooleanClause.Occur.SHOULD);
        }
        for (String code : codes(query)) {
            words.add(new BoostQuery(new TermQuery(new Term("code", code)), 6f), BooleanClause.Occur.SHOULD);
        }
        BooleanQuery content = words.build();
        if (content.clauses().isEmpty()) {
            return List.of();
        }
        BooleanQuery.Builder all = new BooleanQuery.Builder().add(content, BooleanClause.Occur.MUST);
        Query filter = filter(scope);
        if (filter != null) {
            all.add(filter, BooleanClause.Occur.FILTER);
        }
        return search(all.build(), limit);
    }

    List<String> vector(Scope scope, float[] vector, int limit) throws IOException {
        return search(new KnnFloatVectorQuery("vector", vector, limit, filter(scope)), limit);
    }

    private static Query filter(Scope scope) {
        if (!scope.everything() && scope.groupId() == null) {
            throw new IllegalArgumentException("检索范围为空");
        }
        BooleanQuery.Builder filter = new BooleanQuery.Builder();
        boolean any = false;
        if (scope.groupId() != null) {
            filter.add(new TermQuery(new Term("group", scope.groupId().toString())), BooleanClause.Occur.FILTER);
            any = true;
        }
        if (!scope.types().isEmpty()) {
            BooleanQuery.Builder types = new BooleanQuery.Builder();
            scope.types().forEach(type -> types.add(new TermQuery(new Term("type", type)), BooleanClause.Occur.SHOULD));
            filter.add(types.build(), BooleanClause.Occur.FILTER);
            any = true;
        }
        if (scope.fromMillis() != null || scope.untilMillis() != null) {
            filter.add(LongPoint.newRangeQuery("time", scope.fromMillis() == null ? Long.MIN_VALUE : scope.fromMillis(),
                    scope.untilMillis() == null ? Long.MAX_VALUE : scope.untilMillis() - 1), BooleanClause.Occur.FILTER);
            any = true;
        }
        return any ? filter.build() : null;
    }

    private List<String> search(Query query, int limit) throws IOException {
        IndexSearcher searcher = searchers.acquire();
        try {
            TopDocs top = searcher.search(query, limit);
            List<String> ids = new ArrayList<>();
            for (ScoreDoc hit : top.scoreDocs) {
                ids.add(searcher.storedFields().document(hit.doc, Set.of("id")).get("id"));
            }
            return ids;
        } finally {
            searchers.release(searcher);
        }
    }
}
