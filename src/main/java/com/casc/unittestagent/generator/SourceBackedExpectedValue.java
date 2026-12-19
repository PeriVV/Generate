package com.casc.unittestagent.generator;

import com.casc.unittestagent.model.MethodModel;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import java.math.BigInteger;
import java.util.*;

/** Small, closed set of source-backed regression values. Never executes the SUT to obtain an expectation. */
final class SourceBackedExpectedValue {
    static Optional<String> expected(MethodModel method,Map<String,String> inputs) {
        try {
            var values=new HashMap<String,Expression>();
            for(var entry:inputs.entrySet()) {
                try { values.put(entry.getKey(),value(StaticJavaParser.parseExpression(entry.getValue()),Map.of())); }
                catch(RuntimeException unsupported){ /* Only values needed by the selected source path must be known. */ }
            }
            String body=method.getMethodBodyText().strip();
            var statements=body.startsWith("{")?StaticJavaParser.parseBlock(body):StaticJavaParser.parseMethodDeclaration(body).getBody().orElseThrow();
            Expression expected=walk(statements,values).orElseThrow();
            String type=method.getReturnType().replace("java.lang.","");
            if(expected instanceof NullLiteralExpr && !Set.of("void","int","long","short","byte","char","boolean","float","double").contains(type))return Optional.of("null");
            if(type.equals("String") && expected instanceof StringLiteralExpr || type.equals("boolean") && expected instanceof BooleanLiteralExpr)return Optional.of(expected.toString());
            if(Set.of("int","long","short","byte","char","float","double").contains(type) && !(expected instanceof BooleanLiteralExpr) && !(expected instanceof StringLiteralExpr))
                return Optional.of("("+type+") ("+expected+")");
            if(Set.of("Integer","Long","Short","Byte","Character","Float","Double","Boolean").contains(type)) {
                String primitive=switch(type){case "Integer"->"int";case "Character"->"char";case "Boolean"->"boolean";default->type.toLowerCase();};
                return Optional.of(type+".valueOf(("+primitive+") ("+expected+"))");
            }
        } catch(RuntimeException unsupported) { /* Complex control flow and unknown values need model/user evidence. */ }
        return Optional.empty();
    }
    private static Optional<Expression> walk(Statement statement,Map<String,Expression> values) {
        if(statement instanceof BlockStmt block) {
            var scope = new HashMap<>(values);
            for(var child:block.getStatements()){var answer=walk(child,scope);if(answer.isPresent())return answer;}return Optional.empty();
        }
        if(statement instanceof ReturnStmt returned)return Optional.of(value(returned.getExpression().orElseThrow(),values));
        if (statement instanceof ExpressionStmt stmt && stmt.getExpression() instanceof VariableDeclarationExpr vars
                && vars.getVariables().size() == 1) {
            var local = vars.getVariable(0);
            if (Set.of("int", "var").contains(local.getTypeAsString())
                    && local.getInitializer().orElse(null) instanceof MethodCallExpr call
                    && call.getNameAsString().equals("indexOf") && call.getArguments().size() == 1
                    && value(call.getScope().orElseThrow(), values) instanceof StringLiteralExpr text
                    && value(call.getArgument(0), values) instanceof StringLiteralExpr delimiter) {
                int index = text.asString().indexOf(delimiter.asString());
                values.put(local.getNameAsString(), StaticJavaParser.parseExpression(Integer.toString(index)));
                return Optional.empty();
            }
        }
        if(statement instanceof IfStmt condition) {
            boolean take=bool(value(condition.getCondition(),values));
            return take?walk(condition.getThenStmt(),values):condition.getElseStmt().flatMap(s->walk(s,values));
        }
        if(statement instanceof EmptyStmt)return Optional.empty();
        throw new IllegalArgumentException("unsupported source path");
    }
    private static Expression value(Expression expression,Map<String,Expression> values) {
        if(expression instanceof EnclosedExpr enclosed)return value(enclosed.getInner(),values);
        if(expression instanceof LiteralExpr literal)return literal.clone();
        if(expression instanceof NameExpr name)return Objects.requireNonNull(values.get(name.getNameAsString())).clone();
        if(expression instanceof UnaryExpr unary) {
            var operand=value(unary.getExpression(),values);
            if(unary.getOperator()==UnaryExpr.Operator.LOGICAL_COMPLEMENT)return new BooleanLiteralExpr(!bool(operand));
            if(unary.getOperator()==UnaryExpr.Operator.MINUS && (operand instanceof IntegerLiteralExpr||operand instanceof LongLiteralExpr))return new UnaryExpr(operand,UnaryExpr.Operator.MINUS);
        }
        if(expression instanceof ConditionalExpr conditional)return value(bool(value(conditional.getCondition(),values))?conditional.getThenExpr():conditional.getElseExpr(),values);
        if(expression instanceof BinaryExpr binary) {
            var left=value(binary.getLeft(),values); var op=binary.getOperator();
            if(op==BinaryExpr.Operator.AND && !bool(left))return new BooleanLiteralExpr(false);
            if(op==BinaryExpr.Operator.OR && bool(left))return new BooleanLiteralExpr(true);
            var right=value(binary.getRight(),values);
            if(op==BinaryExpr.Operator.AND||op==BinaryExpr.Operator.OR)return new BooleanLiteralExpr(bool(right));
            boolean equal;
            if(left instanceof NullLiteralExpr || right instanceof NullLiteralExpr)equal=left instanceof NullLiteralExpr && right instanceof NullLiteralExpr;
            else if(left instanceof BooleanLiteralExpr && right instanceof BooleanLiteralExpr)equal=bool(left)==bool(right);
            else {
                int compare=integer(left).compareTo(integer(right));
                return new BooleanLiteralExpr(switch(op){case LESS->compare<0;case LESS_EQUALS->compare<=0;case GREATER->compare>0;case GREATER_EQUALS->compare>=0;
                    case EQUALS->compare==0;case NOT_EQUALS->compare!=0;default->throw new IllegalArgumentException();});
            }
            return new BooleanLiteralExpr(switch(op){case EQUALS->equal;case NOT_EQUALS->!equal;default->throw new IllegalArgumentException();});
        }
        if(expression instanceof MethodCallExpr call && call.getScope().isPresent()) {
            var scope=value(call.getScope().get(),values);
            if(scope instanceof StringLiteralExpr text && call.getArguments().isEmpty())return switch(call.getNameAsString()) {
                case "isEmpty"->new BooleanLiteralExpr(text.asString().isEmpty());case "isBlank"->new BooleanLiteralExpr(text.asString().isBlank());
                case "length"->new IntegerLiteralExpr(Integer.toString(text.asString().length()));case "trim"->new StringLiteralExpr().setString(text.asString().trim());default->throw new IllegalArgumentException();
            };
        }
        throw new IllegalArgumentException("unknown regression value");
    }
    private static boolean bool(Expression expression){return expression.asBooleanLiteralExpr().getValue();}
    private static BigInteger integer(Expression expression) {
        if(expression instanceof UnaryExpr unary && unary.getOperator()==UnaryExpr.Operator.MINUS)return integer(unary.getExpression()).negate();
        if(expression instanceof CharLiteralExpr character)return BigInteger.valueOf(character.asChar());
        String text=expression instanceof IntegerLiteralExpr i?i.getValue():expression instanceof LongLiteralExpr l?l.getValue():"";
        if(!text.matches("[0-9_]+[lL]?"))throw new IllegalArgumentException();return new BigInteger(text.replace("_","").replaceAll("[lL]$",""));
    }
    private SourceBackedExpectedValue() { }
}
