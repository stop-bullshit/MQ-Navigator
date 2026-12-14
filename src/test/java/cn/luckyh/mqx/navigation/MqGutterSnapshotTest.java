package cn.luckyh.mqx.navigation;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.codeInsight.daemon.LineMarkerInfo;
import com.intellij.openapi.diagnostic.RuntimeExceptionWithAttachments;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiIdentifier;
import com.intellij.psi.PsiMethodCallExpression;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.ServiceContainerUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import cn.luckyh.mqx.model.MqDestination;
import cn.luckyh.mqx.model.MqEndpoint;
import cn.luckyh.mqx.parser.MqEndpointParser;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MQ行号图标只读取有效快照，不触发方法解析。
 *
 * @author heng.wang
 * @since 2026-12-14
 */
public class MqGutterSnapshotTest extends BasePlatformTestCase {

    private final AtomicInteger scans = new AtomicInteger();
    private final AtomicInteger anchorParses = new AtomicInteger();
    private final MqLineMarkerProvider provider = new MqLineMarkerProvider();
    private MqNavigationService service;
    private PsiIdentifier mqAnchor;
    private List<MqEndpoint.Role> snapshotRoles = List.of(MqEndpoint.Role.PRODUCER);
    private RuntimeException scanFailure;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        // 图标查询使用独立服务，解析器将索引失配作为禁止调用的边界
        service = new MqNavigationService(getProject());
        ServiceContainerUtil.replaceService(getProject(), MqNavigationService.class,
                service, getTestRootDisposable());
        Disposer.register(getTestRootDisposable(), service);
        MqEndpointParser guardedParser = new MqEndpointParser() {
            @Override
            public List<MqEndpoint> collectEndpoints(
                    Project project, GlobalSearchScope scope, Set<Object> dependencies) {
                scans.incrementAndGet();
                if (scanFailure != null) {
                    throw scanFailure;
                }
                if (mqAnchor == null) {
                    return List.of();
                }
                // 受控端点只验证快照角色和位置，不执行业务方法解析
                List<MqEndpoint> endpoints = new ArrayList<>();
                for (MqEndpoint.Role role : snapshotRoles) {
                    endpoints.add(MqEndpointParser.endpoint(mqAnchor, MqEndpoint.SystemType.RABBITMQ, role,
                            MqDestination.rabbitConsumer("events", "orders", List.of("route"), "direct"),
                            MqEndpoint.ResolutionState.STATIC, null));
                }
                return endpoints;
            }

            @Override
            public Optional<MqEndpoint> parseAnchor(PsiElement anchor, Set<Object> dependencies) {
                anchorParses.incrementAndGet();
                throw new RuntimeExceptionWithAttachments("file text mismatch");
            }
        };
        Field parsers = MqNavigationService.class.getDeclaredField("parsers");
        parsers.setAccessible(true);
        parsers.set(service, List.of(guardedParser));
    }

    public void testColdOrdinaryCallDoesNotParseOrScan() {
        // 普通调用的冷图标查询不触发可能失配的Java索引
        PsiFile file = myFixture.configureByText("OrdinaryCalls.java", """
                class OrdinaryCalls {
                    void persist() {}
                    void update() { persist(); }
                }
                """);

        assertNull(provider.getLineMarkerInfo(calls(file).get(0)));
        assertEquals(0, scans.get());
        assertEquals(0, anchorParses.get());
    }

    public void testWarmSnapshotMatchesFileAndOffsetWithoutParsing() throws Exception {
        // 同名调用只有已扫描的文件和位置显示消息图标
        String text = "class FirstCalls { void send() {} void publish() { send(); send(); } }";
        PsiFile file = myFixture.configureByText("FirstCalls.java", text);
        PsiFile other = myFixture.addFileToProject("other/OtherCalls.java",
                text.replace("FirstCalls", "OtherCalls"));
        List<PsiIdentifier> sourceCalls = calls(file);
        PsiIdentifier otherCall = calls(other).get(0);
        mqAnchor = sourceCalls.get(0);
        assertEquals(mqAnchor.getTextOffset(), otherCall.getTextOffset());
        warmSnapshot();

        List<LineMarkerInfo<?>> markers = slowMarkers(List.of(mqAnchor, sourceCalls.get(1), otherCall));

        assertEquals(1, markers.size());
        assertSame(mqAnchor, markers.get(0).getElement());
        assertNull(provider.getLineMarkerInfo(mqAnchor));
        assertEquals(1, scans.get());
        assertEquals(0, anchorParses.get());
    }

    public void testSlowPassBuildsColdSnapshotAndRecoversAfterEdit() throws Exception {
        // 慢速批处理先生成冷快照，源码变化后再恢复新的图标位置
        PsiFile file = myFixture.configureByText("EditableCalls.java",
                "class EditableCalls { void send() {} void publish() { send(); } }");
        mqAnchor = calls(file).get(0);
        assertNull(provider.getLineMarkerInfo(mqAnchor));
        assertEquals(0, scans.get());
        assertEquals(1, slowMarkers(List.of(mqAnchor)).size());

        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            myFixture.getEditor().getDocument().insertString(0, "// 更新消息代码\n");
            PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        });
        mqAnchor = calls(file).get(0);
        assertNull(provider.getLineMarkerInfo(mqAnchor));
        assertEquals(1, scans.get());

        List<LineMarkerInfo<?>> markers = slowMarkers(List.of(mqAnchor));

        assertEquals(1, markers.size());
        assertSame(mqAnchor, markers.get(0).getElement());
        assertEquals(2, scans.get());
        assertEquals(0, anchorParses.get());
    }

    public void testTopologyRolesDoNotCreateGutterMarkers() throws Exception {
        // 队列、绑定和交换机端点保留在拓扑视图，不显示收发图标
        PsiFile file = myFixture.configureByText("TopologyCalls.java",
                "class TopologyCalls { void declare() {} void setup() { declare(); } }");
        mqAnchor = calls(file).get(0);
        snapshotRoles = List.of(MqEndpoint.Role.DECLARATION,
                MqEndpoint.Role.BINDING, MqEndpoint.Role.EXCHANGE_DECLARATION);

        assertEmpty(slowMarkers(List.of(mqAnchor)));
        assertEquals(1, scans.get());
        assertEquals(0, anchorParses.get());
    }

    public void testUncommittedPrefixKeepsCommittedPsiAnchorPosition() throws Exception {
        // 其它文件未提交的文档偏移不改变当前PSI端点位置
        PsiFile file = myFixture.addFileToProject("physical/PrefixCalls.java",
                "class PrefixCalls { void send() {} void publish() { send(); } }");
        mqAnchor = calls(file).get(0);
        int committedOffset = mqAnchor.getTextOffset();
        PsiDocumentManager documents = PsiDocumentManager.getInstance(getProject());
        var document = documents.getDocument(file);
        assertNotNull(document);
        String prefix = "// pending edit\n";
        WriteCommandAction.runWriteCommandAction(getProject(), () -> document.insertString(0, prefix));
        assertFalse(documents.isCommitted(document));
        assertEquals(committedOffset + prefix.length(), document.getText().indexOf("send();"));

        List<LineMarkerInfo<?>> markers = slowMarkers(List.of(mqAnchor));

        assertEquals(1, markers.size());
        assertSame(mqAnchor, markers.get(0).getElement());
        assertFalse(documents.isCommitted(document));
        assertEquals(1, scans.get());
        assertEquals(0, anchorParses.get());
    }

    public void testSlowPassPreservesCancellation() {
        // 平台取消扫描时继续传播取消信号，不将结果当作空快照
        PsiFile file = myFixture.configureByText("CanceledCalls.java",
                "class CanceledCalls { void send() {} void publish() { send(); } }");
        scanFailure = new ProcessCanceledException();

        assertThrows(ProcessCanceledException.class, () -> ProgressManager.getInstance().runProcess(() -> {
            List<LineMarkerInfo<?>> markers = new ArrayList<>();
            provider.collectSlowLineMarkers(calls(file), markers);
        }, new EmptyProgressIndicator()));
        assertEquals(0, anchorParses.get());
    }

    private List<PsiIdentifier> calls(PsiFile file) {
        return PsiTreeUtil.findChildrenOfType(file, PsiMethodCallExpression.class).stream()
                .map(call -> (PsiIdentifier) call.getMethodExpression().getReferenceNameElement())
                .toList();
    }

    private void warmSnapshot() throws Exception {
        // 后台扫描单独完成，图标断言只读取已有结果
        List<MqEndpoint> endpoints = ApplicationManager.getApplication().executeOnPooledThread(() ->
                ProgressManager.getInstance().runProcess(() ->
                                DumbService.getInstance(getProject()).runReadActionInSmartMode(service::currentEndpoints),
                        new EmptyProgressIndicator())).get();
        assertEquals(1, endpoints.size());
    }

    private List<LineMarkerInfo<?>> slowMarkers(List<PsiIdentifier> anchors) throws Exception {
        // 批量图标收集运行在智能模式后台读操作中
        return ApplicationManager.getApplication().executeOnPooledThread(() ->
                ProgressManager.getInstance().runProcess(() ->
                        DumbService.getInstance(getProject()).runReadActionInSmartMode(() -> {
                            List<LineMarkerInfo<?>> markers = new ArrayList<>();
                            provider.collectSlowLineMarkers(anchors, markers);
                            return markers;
                        }), new EmptyProgressIndicator())).get();
    }
}
