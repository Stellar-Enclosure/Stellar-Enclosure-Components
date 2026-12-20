package top.egon.cola.component.rag.execution;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import top.egon.cola.component.rag.api.RagAnswerService;
import top.egon.cola.component.rag.api.RagSearchService;
import top.egon.cola.component.rag.api.RagSearchService.Candidate;
import top.egon.cola.component.rag.api.RagSearchService.Query;
import top.egon.cola.component.rag.api.RagSearchService.RerankItem;
import top.egon.cola.component.rag.chunk.SmartFormatChunker;
import top.egon.cola.component.rag.common.exception.RagValidationException;
import top.egon.cola.component.rag.fusion.ReciprocalRankFusion;
import top.egon.cola.component.rag.index.RagEmbeddingBatch;
import top.egon.cola.component.rag.retrieval.KnowledgeLexicalTokenizer;

import static org.assertj.core.api.Assertions.*;

class SharedRagPipelineTest {
    private static final List<Candidate<String>> CANDIDATES = List.of(
            new Candidate<>("a", "A", .8, null, true),
            new Candidate<>("b", "B", .1, .2, false),
            new Candidate<>("a", "A", .4, .9, false),
            new Candidate<>("empty", "missing", null, null, false));

    @Test void fusionCountsEachKeyOncePerChannelAndRetainsOriginalRanks() {
        var ranked = ReciprocalRankFusion.fuse(List.of("a","a","b"), List.of("b","a"), Function.identity(),60,1,1);
        assertThat(ranked).hasSize(2);
        assertThat(ranked.getFirst().key()).isEqualTo("a");
        assertThat(ranked.getFirst().score()).isCloseTo(1.0/61 + 1.0/62, within(1e-12));
        assertThat(ranked.getLast().vectorRank()).isEqualTo(3);
    }

    @Test void hybridThresholdUsesNormalizedScoreAndNotRawRrf() {
        var result = RagSearchService.search(new Query("HYBRID", 8, .9, .6, .4, false), CANDIDATES, null);
        assertThat(result.hits()).hasSize(1);
        var hit = result.hits().getFirst();
        assertThat(hit.value()).isEqualTo("A");
        assertThat(hit.finalScore()).isCloseTo(1.0,within(1e-10));
        assertThat(hit.fusionScore()).isCloseTo(1.0/61,within(1e-10));
        assertThat(hit.vectorScore()).isEqualTo(.8);
        assertThat(hit.lexicalScore()).isEqualTo(.9);
        assertThat(hit.matchedChannels()).contains("VECTOR","KEYWORD","EXACT");
    }

    @Test void rerankFiltersAfterScoringAndInvalidResultsDegradeAsOneUnit() {
        var query = new Query("HYBRID",2,.85,.6,.4,true);
        var ranked = RagSearchService.search(query,CANDIDATES,
                docs -> List.of(new RerankItem(0,.04),new RerankItem(1,.95)));
        assertThat(ranked.reranked()).isTrue();
        assertThat(ranked.hits()).extracting(RagSearchService.Hit::value).containsExactly("B");
        for (var response : List.of(List.<RerankItem>of(), List.of(new RerankItem(0,.99)),
                List.of(new RerankItem(0,.99),new RerankItem(0,.8)),
                List.of(new RerankItem(0,.99),new RerankItem(9,.8)),
                List.of(new RerankItem(0,.99),new RerankItem(1,Double.NaN)))) {
            var fallback = RagSearchService.search(query,CANDIDATES,docs -> response);
            assertThat(fallback.degraded()).isTrue();
            assertThat(fallback.reranked()).isFalse();
            assertThat(fallback.hits().getFirst().value()).isEqualTo("A");
            assertThat(fallback.hits().getFirst().rerankScore()).isNull();
        }
    }

    @Test void incomparableVectorSpacesReceiveIndependentRanks() {
        var a = new Candidate<>("a", "east", .12, null, false);
        var b = new Candidate<>("b", "west", .99, null, false);
        var response = RagSearchService.search(new Query("HYBRID",2,0,.6,.4,false),
                List.of(b,a),null,Function.identity());
        assertThat(response.hits()).extracting(RagSearchService.Hit::value).containsExactly("east","west");
        assertThat(response.hits().getFirst().vectorScore()).isEqualTo(.12);
        assertThat(response.hits().getFirst().finalScore()).isEqualTo(response.hits().getLast().finalScore());
    }

    @Test void singleChannelIgnoresOtherScoresAndKeepsEmptySeparateFromFailure() {
        var keyword = new Query("KEYWORD", 5,0,.6,.4,false);
        assertThat(RagSearchService.search(keyword,List.of(new Candidate<>("v","V",.9,null,false)),null).hits()).isEmpty();
        assertThat(RagSearchService.search(new Query("VECTOR",5,.5,.6,.4,false), CANDIDATES,null).hits())
                .extracting(RagSearchService.Hit::value).containsExactly("A");
        assertThatThrownBy(() -> new Query("UNKNOWN", 2, 0,.6,.4,false)).isInstanceOf(RagValidationException.class);
        assertThatThrownBy(() -> new Query("HYBRID", 2, Double.NaN,.6,.4,false)).isInstanceOf(RagValidationException.class);
    }

    @Test void citationValidationRespectsEvidenceBoundariesAndIncludesOriginalQuestion() {
        assertThat(RagAnswerService.citedIndices("说明[2][1] 和 [2] [5]",2)).containsExactly(1,0);
        assertThat(RagAnswerService.hasInvalidCitations("[0] [5]",2)).isTrue();
        assertThat(RagAnswerService.hasInvalidCitations("[9999999999999999]",2)).isTrue();
        assertThat(RagAnswerService.rewrite("它如何配置？",List.of("动态线程池是什么"),true)).contains("动态线程池");
        assertThat(RagAnswerService.rewrite("它如何配置？",List.of("动态线程池是什么"),false)).isEqualTo("它如何配置？");
        var prompt = RagAnswerService.assemble("规则","历史",List.of("数据".repeat(2000)),"完整问题",512);
        assertThat(prompt).contains("[1]","完整问题").hasSizeLessThanOrEqualTo(512);
    }

    @Test void workflowChecksEveryRevisionBeforeAndAfterGenerationAndDiscardsUnsupportedCitations() {
        var checks = new AtomicInteger();
        var response = RagAnswerService.answer("规则","","问题", 1000,List.of("a","b"),
                row -> checks.incrementAndGet(), Function.identity(),
                prompt -> new RagAnswerService.Generation("[9]","chat",true), () -> "[1] 摘录");
        assertThat(checks.get()).isEqualTo(4);
        assertThat(response.answer()).isEqualTo("[1] 摘录");
        assertThat(response.citedIndices()).containsExactly(0);
        assertThat(response.multimodalUsed()).isFalse();
        assertThat(response.outcome()).isEqualTo("EXTRACTIVE_FALLBACK");
        assertThatThrownBy(() -> RagAnswerService.answer("规则","","问题",1000,List.of("a"),
                row -> { if (checks.incrementAndGet() == 6) throw new IllegalStateException("changed"); },
                Function.identity(), prompt -> new RagAnswerService.Generation("[1]","chat",false),
                () -> "unreachable")).hasMessage("changed");
    }

    @Test void keywordOnlyUsesOnlyAuthorizedLexicalCallback() {
        var query = new Query("KEYWORD", 2, 0, .6, .4, false);
        var result = RagSearchService.<String,String>retrieve(query, "allowed",
                (scope, limit) -> { throw new AssertionError("vector called"); },
                (scope, limit) -> List.of(new Candidate<>("r1",scope,null,.9,false)),null, ignored -> "s");
        assertThat(result.hits().getFirst().value()).isEqualTo("allowed");
        assertThatThrownBy(() -> RagSearchService.<String,String>retrieve(query,"allowed", null,
                (scope, limit) -> { throw new IllegalStateException("unavailable"); },null, ignored -> "s"))
                .hasMessage("unavailable");
    }

    @Test void embedsInBatchesWithSpaceAndDimensionChecks() {
        var calls = new AtomicInteger();
        var rows = RagEmbeddingBatch.embed("model","space",2,List.of("x","y","z"),2, batch -> {
            calls.incrementAndGet();
            return batch.stream().map(ignored -> new float[]{0,1}).toList();
        });
        assertThat(rows).hasSize(3);
        assertThat(calls.get()).isEqualTo(2);
        for (float[] v : List.of(new float[]{0,0},new float[]{1},new float[]{1,Float.POSITIVE_INFINITY})) {
            assertThatThrownBy(() -> RagEmbeddingBatch.embed("m","s",2,List.of("x"),1, batch -> List.of(v)))
                    .isInstanceOf(RagValidationException.class);
        }
    }

    @Test void rejectsUnboundedChunkLoopsAndDoesNotGenerateWithoutSources() {
        assertThatThrownBy(() -> new SmartFormatChunker.ChunkingOptions("TOKEN", 0, 0))
                .isInstanceOf(RagValidationException.class);
        var answer = RagAnswerService.answer("instruction", "", "question", 1000, List.<String>of(),
                item -> { throw new AssertionError("empty"); }, Function.identity(),
                prompt -> { throw new AssertionError("generated"); }, () -> "unexpected");
        assertThat(answer.outcome()).isEqualTo("NO_EVIDENCE");
        assertThat(answer.citedIndices()).isEmpty();
    }

    @Test void hostSuppliesLexiconAndChunkMetadataWithoutSpringOrVectorStore() {
        assertThat(new KnowledgeLexicalTokenizer(Set.of("多标检索")).extractTokens("多标检索",false)).contains("多标检索");
        var chunker = new SmartFormatChunker();
        var chunks = chunker.chunkDocument(List.of(new SmartFormatChunker.InputSegment("IMAGE","图片标题",2,"章节",4)),null,null);
        assertThat(chunks.getFirst().contextualText()).contains("章节","第2页","图片标题");
        assertThat(chunks.getFirst().assetIndex()).isEqualTo(4);
    }
}
