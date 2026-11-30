package cn.luckyh.mqx.navigation;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.util.Disposer;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.ServiceContainerUtil;
import com.intellij.testFramework.fixtures.BasePlatformTestCase;
import com.intellij.ui.treeStructure.SimpleTree;
import com.intellij.util.ui.UIUtil;
import cn.luckyh.mqx.ui.MqToolWindowService;
import cn.luckyh.mqx.ui.MqTopologyPanel;

import javax.swing.JLabel;
import javax.swing.tree.DefaultMutableTreeNode;
import java.awt.Component;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * MQ后台启动与侧栏自动刷新联动回归。
 *
 * @author heng.wang
 * @since 2026-11-30
 */
public class MqAutoRefreshSidebarTest extends BasePlatformTestCase {

    private MqNavigationService navigationService;
    private MqToolWindowService toolWindowService;
    private Field panelField;

    @Override
    protected String getTestDataPath() {
        return Path.of("src/test/testData").toAbsolutePath().toString();
    }

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.copyDirectoryToProject("stubs", "");

        // 自动刷新服务及其子监听限定在本次测试生命周期
        navigationService = new MqNavigationService(getProject());
        ServiceContainerUtil.replaceService(getProject(), MqNavigationService.class,
                navigationService, getTestRootDisposable());
        Disposer.register(getTestRootDisposable(), navigationService);
        toolWindowService = new MqToolWindowService(getProject());
        ServiceContainerUtil.replaceService(getProject(), MqToolWindowService.class,
                toolWindowService, getTestRootDisposable());
        panelField = MqToolWindowService.class.getDeclaredField("panel");
        panelField.setAccessible(true);
    }

    public void testBackgroundStartupPublishesEndpointsBeforeSidebarCreation() throws Exception {
        // 后台启动入口先生成端点，不依赖侧栏创建或主动查询
        myFixture.configureByText("AutoRefreshSidebarSource.java", source("background.orders"));
        assertNull(panelField.get(toolWindowService));

        ApplicationManager.getApplication().executeOnPooledThread(() -> {
            assertFalse(ApplicationManager.getApplication().isDispatchThread());
            new MqAutoRefreshActivity().runActivity(getProject());
        }).get(10, TimeUnit.SECONDS);

        PlatformTestUtil.waitWithEventsDispatching("background RabbitMQ snapshot", () ->
                navigationService.getState().endpoints.stream()
                        .anyMatch(endpoint -> "background.orders".equals(endpoint.queue)), 20);
        assertNull("Background scanning must not require a sidebar panel", panelField.get(toolWindowService));
    }

    public void testOpenedSidebarUpdatesAfterCommittedSourceEdit() throws Exception {
        // 已打开侧栏直接观察自动扫描结果，不主动调用刷新入口
        myFixture.configureByText("AutoRefreshSidebarSource.java", source("before.orders"));
        MqTopologyPanel panel = new MqTopologyPanel(getProject());
        panelField.set(toolWindowService, panel);
        SimpleTree tree = UIUtil.findComponentOfType(panel, SimpleTree.class);
        assertNotNull(tree);

        ApplicationManager.getApplication().executeOnPooledThread(() ->
                new MqAutoRefreshActivity().runActivity(getProject())).get(10, TimeUnit.SECONDS);
        PlatformTestUtil.waitWithEventsDispatching("initial sidebar queue", () ->
                renderedLabels(tree).stream().anyMatch(label -> label.contains("before.orders")), 20);

        // 队列源码提交后，既有Swing树自动替换为新的队列名
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            myFixture.getEditor().getDocument().setText(source("after.orders"));
            PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        });

        PlatformTestUtil.waitWithEventsDispatching("updated sidebar queue", () -> {
            List<String> labels = renderedLabels(tree);
            return labels.stream().anyMatch(label -> label.contains("after.orders"))
                    && labels.stream().noneMatch(label -> label.contains("before.orders"));
        }, 20);
    }

    private String source(String queue) {
        return """
                class AutoRefreshSidebarSource {
                    @org.springframework.amqp.rabbit.annotation.RabbitListener(queues = "%s")
                    void consume(Object message) {}
                }
                """.formatted(queue);
    }

    private List<String> renderedLabels(SimpleTree tree) {
        // 侧栏断言读取实际渲染文字，不通过端点查询驱动扫描
        List<String> labels = new ArrayList<>();
        DefaultMutableTreeNode root = (DefaultMutableTreeNode) tree.getModel().getRoot();
        var nodes = root.breadthFirstEnumeration();
        while (nodes.hasMoreElements()) {
            DefaultMutableTreeNode node = (DefaultMutableTreeNode) nodes.nextElement();
            Component component = tree.getCellRenderer().getTreeCellRendererComponent(
                    tree, node, false, false, node.isLeaf(), 0, false);
            labels.add(((JLabel) component).getText());
        }
        return labels;
    }
}
