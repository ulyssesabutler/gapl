grammar CST;

/**
 * TOKENS
 */

// Keywords
Interface: 'interface';
Wire: 'wire';
Function: 'function';
Declare: 'declare';
If: 'if';
Else: 'else';
Null: 'null';
True: 'true';
False: 'false';
In: 'in';
Out: 'out';
Inout: 'inout';
Integer: 'integer';
View: 'view';
Of: 'of';
Datatype: 'datatype';
Single: 'single';
Stream: 'stream';
Infinite: 'infinite';
Seq: 'seq';
Choice: 'choice';
Repeat: 'repeat';
Stage: 'stage';

// Punctuation
ParenL: '(';
ParenR: ')';
CurlyL: '{';
CurlyR: '}';
SquareL: '[';
SquareR: ']';
AngleL: '<';
AngleR: '>';

Colon: ':';
SemiColon: ';';

// Operators
Add: '+';
Subtract: '-';
Multiply: '*';
Divide: '/';
Remainder: '%';
Equals: '==';
NotEquals: '!=';
GreaterThanEquals: '>=';
LessThanEquals: '<=';
Connector: '=>';
Arrow: '->';
Comma: ',';
Dot: '.';
At: '@';
LogicalAnd: '&&';
LogicalOr: '||';

LineComment: '//' ~[\r\n]* -> channel(HIDDEN);
BlockComment: '/*' .*? '*/' -> channel(HIDDEN);

WhiteSpace: [ \t\r\n]+ -> skip;
// Decimal, or hexadecimal with a 0x prefix; underscores may separate digits in either (0x2b7e_1516, 1_000).
IntLiteral: [0-9] [0-9_]* | '0' [xX] [0-9a-fA-F] [0-9a-fA-F_]*;
Id: [a-zA-Z_] [a-zA-Z0-9_]*;

program: (interfaceDefinition | datatypeDefinition | functionDefinition)+;

atom: identifier=Id parameterValues?;

accessor:
      SquareL index=expression SquareR #vectorItemAccessor
    | SquareL startIndex=expression Colon endIndex=expression SquareR #vectorSliceAccessor
    | Dot portIdentifier=Id #memberAccessor
;

expression:
      atom #atomExpression
    | Wire #wireExpression
    | True #trueExpression
    | False #falseExpression
    | value=IntLiteral #literalExpression
    | expression accessor #accessorExpression
    | ParenL expression ParenR #parenExpression
    | lhs=expression op=(Multiply|Divide|Remainder) rhs=expression #multiplicaitonExpression
    | lhs=expression op=(Add|Subtract) rhs=expression #additionExpression
    | lhs=expression op=(AngleR|AngleL|GreaterThanEquals|LessThanEquals) rhs=expression #relationalExpression
    | lhs=expression op=(Equals|NotEquals) rhs=expression #equalityExpression
    | lhs=expression LogicalAnd rhs=expression #logicalAndExpression
    | lhs=expression LogicalOr rhs=expression #logicalOrExpression
;

recordTransformerEntry: portIdentifier=Id Colon circuitExpression;
vectorTransformerEntry: index=expression Colon circuitExpression;

transformer:
      CurlyL recordTransformerEntry* CurlyR #recordTransformer
    | SquareL vectorTransformerEntry* SquareR #vectorTransformer
;

circuitExpressionType:
      type=datatypeExpression #basicCircuitExpressionType
    | transformer transformerType=(In|Out|Inout) interfaceType=expression #transformerCircuitExpressionType
;

circuitExpression: circuitGroupExpression (Connector circuitGroupExpression)*;

circuitGroupExpression: circuitNodeExpression (Comma circuitNodeExpression)* Comma?;

// A protocol annotation (type-system.md §5). On a function definition it names the function's protocol
// (none means @pure); on a call it marks an island - a coercion into the caller's protocol. A @valid
// definition may add a spacing: `@valid(4)` (items at least 4 cycles apart) or `@valid(*)` (the compiler's
// choice).
protocolAnnotation: At protocol=Id (ParenL (cycles=IntLiteral | free=Multiply) ParenR)?;

circuitNodeExpression:
      expression protocolAnnotation? #loneCircuitExpression
    | Declare declaredIdentifier=Id arraySize? Colon circuitExpressionType protocolAnnotation? #declaredCircuitExpression
    | ParenL circuitExpression ParenR #parenCircuitExpression
;

parameterValues: ParenL (parameterValue Comma)* parameterValue? ParenR;

// A generic argument: a value or type (a datatype expression covers both), or - for built-in combinators
// only - a lambda whose parameters the caller names (type-system.md §6, "Stage-generic functions"). A function
// argument may carry a coercion mark (`map_lifecycles(D, f()@ready_valid)`, type-system.md §1, 3c design).
parameterValue: lambda | datatypeExpression protocolAnnotation?;
lambda: CurlyL Id (Comma Id)* Arrow body=expression CurlyR;

// TODO: Support null
parameterDefinitionTypeInterfaceList: (expression Comma)* expression?;
parameterDefinitionType:
      Integer #integerParameterDefinitionType
    | Interface #interfaceParameterDefinitionType
    | Datatype (Stage Of bound=expression)? #datatypeParameterDefinitionType
    | inputs=parameterDefinitionTypeInterfaceList Connector outputs=parameterDefinitionTypeInterfaceList #functionParameterDefinitionType
    // A function generic over named parameters (`(I: stage of D, O: stage of E) -> I => O`); the part after
    // `->` is an ordinary function type. Only built-in combinators may declare one.
    | ParenL parameterDefinition (Comma parameterDefinition)* ParenR Arrow
        inputs=parameterDefinitionTypeInterfaceList Connector outputs=parameterDefinitionTypeInterfaceList #genericFunctionParameterDefinitionType
;
parameterDefinition: declaredIdenfier=Id Colon type=parameterDefinitionType;
parameterDefinitionList: ParenL (parameterDefinition Comma)* parameterDefinition? ParenR;

aliasInterfaceDefinition:
    Interface declaredIdentifer=Id
    parameterDefinitionList?
    expression
;

portDefinition: declaredIdentifier=Id Colon interfaceType=expression SemiColon;

recordInterfaceDefinition:
    Interface declaredIdentifer=Id
    parameterDefinitionList?
    // TODO: Inherits
    CurlyL portDefinition* CurlyR
;

// A view names bit ranges of a base interface. Each field's path is an accessor chain from the
// (implicit) base value, so a record member is written `.data[0:47]` and a vector base starts `[0]`.
viewFieldDefinition: declaredIdentifier=Id Colon accessor+ SemiColon;

viewInterfaceDefinition:
    View declaredIdentifer=Id
    parameterDefinitionList?
    Of base=expression
    CurlyL viewFieldDefinition* CurlyR
;

interfaceDefinition: aliasInterfaceDefinition | recordInterfaceDefinition | viewInterfaceDefinition;

// Layer 2 (type-system.md §4). A datatype is a lifecycle over beats of one base interface (`of base`); a
// bare interface where a datatype is expected means `single`. `seq` and `choice` are the braced forms.
datatypeExpression:
      Null #nullDatatype
    | Single ParenL datatypeExpression ParenR #singleDatatype
    | Stream ParenL datatypeExpression ParenR #streamDatatype
    | Infinite ParenL datatypeExpression ParenR #infiniteDatatype
    | Repeat ParenL datatypeExpression Comma count=expression ParenR #repeatDatatype
    | expression #namedDatatype
;

datatypeStage: declaredIdentifier=Id Colon datatypeExpression SemiColon;

datatypeBody:
      kind=(Seq | Choice) CurlyL datatypeStage* CurlyR #compoundDatatypeBody
    | datatypeExpression #aliasDatatypeBody
;

datatypeDefinition:
    Datatype declaredIdentifier=Id
    parameterDefinitionList?
    Of base=expression
    body=datatypeBody
;

// A channel array (type-system.md §1, "channel arrays"): `i[c]: stream(word)` is c channels, each with its own
// handshake - the dimension on the name, as a Verilog unpacked array, so `i: word[c]` stays one channel of c-word
// beats. The same on a `declare`.
arraySize: SquareL size=expression SquareR;

functionIO: declaredIdentifier=Id arraySize? Colon interfaceType=datatypeExpression;
// TODO: Add null
functionIOList:
      Null
    | (functionIO Comma)* functionIO Comma?
;

conditionalCircuitBody: circuitStatement | CurlyL circuitStatement* CurlyR;

conditional:
    If ParenL predicate=conditionalPredicate ParenR ifBody=conditionalCircuitBody
    (Else elseBody=conditionalCircuitBody)?
;

// A static `if`'s condition: an integer expression, or a comparison of datatypes - `I == eth_beat`,
// `I != stream(axi_beat)` - for a function generic over datatypes (type-system.md §6, "Stage-generic
// functions"). A plain `a == b` parses as a comparison either way; the resolver decides by what the names are.
conditionalPredicate:
      lhs=datatypeExpression op=(Equals|NotEquals) rhs=datatypeExpression #comparisonPredicate
    | expression #expressionPredicate
;

circuitStatement:
      conditional #conditionalCircuitStatement
    | circuitExpression SemiColon #nonConditionalCircuitStatement
;

functionDefinition:
    protocolAnnotation?
    Function declaredIdentifier=Id
    parameterDefinitionList?
    input=functionIOList Connector output=functionIOList
    CurlyL (circuitStatement)* CurlyR
;

