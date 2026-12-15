package io.uqp.workspace.domain.engineering;

import com.fasterxml.jackson.databind.JsonNode;
import io.uqp.workspace.WorkspaceApiException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/** All indexes refer to the original definition. Only the execution plan is topologically sorted. */
public final class JobGraph
{
    private static final Pattern KEY = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]{0,63}");

    private record Node(String key, List<String> parents) {}

    private final List<Node> nodes;
    private final List<Integer> order;

    private JobGraph(List<Node> nodes, List<Integer> order)
    {
        this.nodes = List.copyOf(nodes);
        this.order = List.copyOf(order);
    }

    public static JobGraph parse(JsonNode tasks)
    {
        if (tasks == null || !tasks.isArray()) throw invalid("作业任务必须是数组");
        if (tasks.valueStream().noneMatch(t -> t.has("taskKey") || t.has("dependsOn"))) {
            // Legacy jobs remain serial. Never add synthetic keys to their stored or approved JSON.
            return new JobGraph(List.of(), IntStream.range(0, tasks.size()).boxed().toList());
        }
        var nodes = new ArrayList<Node>();
        var indexes = new HashMap<String, Integer>();
        for (JsonNode task : tasks) {
            String key = task.path("taskKey").textValue();
            if (!validKey(key)) {
                throw invalid("第 " + (nodes.size() + 1) + " 个任务需指定 taskKey，以英文字母开头，仅含英文、数字和下划线，最长 64 字符");
            }
            if (indexes.put(key, nodes.size()) != null) throw invalid("任务标识重复 " + key);
            if (!task.path("dependsOn").isArray()) throw invalid("任务 " + key + " 需指定依赖数组 dependsOn，无上游时填 []");
            var parents = new LinkedHashSet<String>();
            for (JsonNode parent : task.get("dependsOn")) {
                String upstream = parent.textValue();
                if (!validKey(upstream)) throw invalid("任务 " + key + " 的上游任务标识无效");
                if (key.equals(upstream)) throw invalid("任务 " + key + " 不能依赖自身");
                if (!parents.add(upstream)) throw invalid("任务 " + key + " 重复依赖 " + upstream);
            }
            nodes.add(new Node(key, List.copyOf(parents)));
        }

        // A newly ready task competes with all other ready tasks in author order.
        var ready = new PriorityQueue<Integer>();
        var children = new ArrayList<List<Integer>>();
        int[] pending = new int[nodes.size()];
        for (int i = 0; i < nodes.size(); i++) children.add(new ArrayList<>());
        for (int i = 0; i < nodes.size(); i++) {
            Node node = nodes.get(i);
            for (String parent : node.parents()) {
                Integer upstream = indexes.get(parent);
                if (upstream == null) throw invalid("任务 " + node.key() + " 依赖的上游任务不存在 " + parent);
                children.get(upstream).add(i);
            }
            pending[i] = node.parents().size();
            if (pending[i] == 0) ready.add(i);
        }
        var order = new ArrayList<Integer>();
        while (!ready.isEmpty()) {
            int index = ready.remove();
            order.add(index);
            for (int child : children.get(index)) {
                if (--pending[child] == 0) ready.add(child);
            }
        }
        if (order.size() != nodes.size()) throw invalid("任务之间存在循环依赖，请调整上游任务");
        return new JobGraph(nodes, order);
    }

    static boolean validKey(String key)
    {
        return key != null && KEY.matcher(key).matches();
    }

    public boolean explicit()
    {
        return !nodes.isEmpty();
    }

    public String key(int index)
    {
        return explicit() ? nodes.get(index).key() : "task_" + (order.get(index) + 1);
    }

    public List<String> parents(int index)
    {
        if (explicit()) return nodes.get(index).parents();
        return index == 0 ? List.of() : List.of(key(index - 1));
    }

    public List<Integer> order()
    {
        return order;
    }

    private static WorkspaceApiException invalid(String message)
    {
        return WorkspaceApiException.badRequest("INVALID_JOB_GRAPH", message);
    }
}
