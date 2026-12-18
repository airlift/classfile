/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.airlift.classfile;

import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDescs;
import java.util.List;

final class CoreExpression
        implements BytecodeExpression
{
    static final int NODE_ESTIMATE = 8;
    static final int LOCAL_ESTIMATE = 4;

    private final ExpressionNode node;
    private final List<BytecodeExpression> children;
    private final int estimate;
    private final int invocations;
    private final boolean hasSynthetic;
    private final boolean hasInvokeDynamic;
    private final boolean hasLocals;
    private final boolean needsLinkageCheck;

    CoreExpression(ExpressionNode node)
    {
        this.node = node;
        // The edges are immutable. Validation, planning and linkage all walk them, often more
        // than once, but each placement still resolves its own locals and synthetic expansions.
        children = node.children();

        // Summarize the immutable tree bottom up. Synthetic expansions depend on placement,
        // so their contents are deliberately excluded and the planner visits them separately.
        int estimate = NODE_ESTIMATE;
        NodeKind kind = classify(node);
        int invocations = kind == NodeKind.INVOCATION ? 1 : 0;
        boolean hasSynthetic = false;
        boolean hasInvokeDynamic = node instanceof ExpressionNode.InvokeDynamic;
        boolean hasLocals = false;
        // Mirror LinkageValidator.node. A call or field can reference a class even
        // when every operand and the result are primitive.
        boolean needsLinkageCheck = kind != NodeKind.SIMPLE || !node.type().isPrimitive();
        for (int index = 0; index < children.size(); index++) {
            switch (children.get(index)) {
                case CoreExpression child -> {
                    estimate += child.estimate;
                    invocations += child.invocations;
                    hasSynthetic |= child.hasSynthetic;
                    hasInvokeDynamic |= child.hasInvokeDynamic;
                    hasLocals |= child.hasLocals;
                    needsLinkageCheck |= child.needsLinkageCheck;
                }
                case LocalValue local -> {
                    needsLinkageCheck |= !local.type().isPrimitive();
                    estimate += LOCAL_ESTIMATE;
                    hasLocals = true;
                }
                case SyntheticExpression _ -> hasSynthetic = true;
            }
        }
        this.estimate = estimate;
        this.invocations = invocations;
        this.hasSynthetic = hasSynthetic;
        this.hasInvokeDynamic = hasInvokeDynamic;
        this.hasLocals = hasLocals;
        this.needsLinkageCheck = needsLinkageCheck || hasSynthetic;
    }

    @Override
    public ClassDesc type()
    {
        return node.type();
    }

    ExpressionNode node()
    {
        return node;
    }

    List<BytecodeExpression> children()
    {
        return children;
    }

    private enum NodeKind
    {
        SIMPLE,
        SYMBOLIC,
        INVOCATION,
    }

    private static NodeKind classify(ExpressionNode node)
    {
        return switch (node) {
            case ExpressionNode.Constant _,
                 ExpressionNode.Binary _,
                 ExpressionNode.Unary _,
                 ExpressionNode.InlineIf _,
                 ExpressionNode.Cast _,
                 ExpressionNode.SetVariable _,
                 ExpressionNode.Increment _,
                 ExpressionNode.Adapter _ -> NodeKind.SIMPLE;
            case ExpressionNode.InstanceOf _,
                 ExpressionNode.ArrayLength _,
                 ExpressionNode.ArrayGet _,
                 ExpressionNode.ArraySet _,
                 ExpressionNode.NewArray _,
                 ExpressionNode.FieldGet _,
                 ExpressionNode.FieldSet _,
                 ExpressionNode.DynamicConstant _,
                 ExpressionNode.BoundConstant _,
                 ExpressionNode.PlaceholderConstant _ -> NodeKind.SYMBOLIC;
            case ExpressionNode.Invoke _,
                 ExpressionNode.NewInstance _,
                 ExpressionNode.BoundMethodHandleInvocation _,
                 ExpressionNode.PlaceholderHandleInvocation _,
                 ExpressionNode.LinkedMethodInvocation _,
                 ExpressionNode.InvokeDynamic _ -> NodeKind.INVOCATION;
        };
    }

    boolean isInvocation()
    {
        return classify(node) == NodeKind.INVOCATION;
    }

    int estimate()
    {
        return estimate;
    }

    int invocations()
    {
        return invocations;
    }

    boolean hasSynthetic()
    {
        return hasSynthetic;
    }

    boolean hasInvokeDynamic()
    {
        return hasInvokeDynamic;
    }

    boolean mayReferenceLocals()
    {
        return hasLocals || hasSynthetic;
    }

    boolean needsLinkageCheck()
    {
        return needsLinkageCheck;
    }

    @Override
    public String toString()
    {
        return node.formatOneLine() + (type().equals(ConstantDescs.CD_void) ? ";" : "");
    }
}
