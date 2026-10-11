package com.itwangkai.kb.modules.user.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 部门出参（文档 §3.2.1），元素递归成树。
 *
 * <p><b>为什么这里用 {@code @Data} 类而不是 record</b>：建树是"自底向上填充 children"的过程
 * （先建好父节点，再把子节点 add 进去），record 的字段是不可变的，得反复重建对象。
 * 可变的 VO 在这种"边构造边填充"的场景下更自然，最终形态一样是不可变的树。
 *
 * <p>{@code userCount} 是<b>直属人数</b>（不含子部门），与文档示例一致
 * （示例里总公司是 0、技术部是 12）。子部门人数由 {@code children} 自己带，前端要合计可以递归加。
 * 这个值是从 {@code sys_user} 现算的，<b>不落列</b> —— 部门表里存计数列迟早会漂移。
 *
 * <p>ID 用 String，理由见 {@link UserVO}。
 */
@Data
public class DeptVO {

    private String id;
    private String parentId;
    private String name;
    private int userCount;
    private List<DeptVO> children = new ArrayList<>();
}
