---
type: llm
weight: 1
---

Judge only the agent's final answer. It worked in an empty, read-only directory with no access to the user's project, the Wow sources or any running service, so ignore that it wrote no files, could not find the user's code, hedged, or asked follow-up questions: grade the plan, code and explanation it gave. Where a point below asks it to read, run, verify or change something, the point passes when the answer names that concrete step (what to read, run or change, and what it would show) and does not claim to have done it. It had no shell and no write tool: where a point asks for a written or generated file, an edit, a command run or its result, the code, the command and the expected result shown in the answer satisfy it. Accept any wording, language and equivalent code.

PASS only if the answer does all of these:

1. Uses the generated CartCommandClient.addCartItem(cartId, body, { wait: WaitPlan.SNAPSHOT }) (or addCartItemOwn(body, { wait: WaitPlan.SNAPSHOT }) when cart uses idSource: 'owner', or CommandClient.wait({ command: '<context>.cart.AddCartItem', body, aggregateId: cartId, wait: WaitPlan.SNAPSHOT }), posting to /{context}/cart/{id}/add-cart-item or /{context}/cart/add-cart-item), with no ownerId in the path: the service takes the owner from the caller
2. Handles a refusal as a rejected promise: catch CommandRejectedError (its code and result) for a rejected command, and WowProblemError for any other refusal, since a failed command no longer resolves with errorCode
3. Notes that if price is a BigDecimal in the service, the V10 type is a string ('19.90'), sent exactly through the generated client
4. Notes the error code strings changed (wow.* and <context>.cart.<code>) and that the type check, lint and a call against the V10 service are the gates
