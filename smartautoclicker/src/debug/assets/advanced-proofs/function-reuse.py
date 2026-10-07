# These are ordinary Python functions. Calling one stays within the caller;
# starting a routine or owned parallel work is always explicit.

def retained(value="Default function value"):
    local = value
    macro.sleep(0.04)
    return local

def verify_caller(name, function, value):
    earlier = value
    returned = retained(value=function(value=value))
    if returned != earlier or value != earlier:
        raise RuntimeError("A reusable function lost its caller's value")
    macro.report(f"{name} retained: {returned}")
    return returned

def finish_without_value():
    return

def tap_observation(observation):
    macro.tap(observation['x'], observation['y'])
    return True

def screen_roundtrip():
    default = retained()
    if default != "Default function value" or finish_without_value() is not None:
        raise RuntimeError("Default arguments or a bare Return behaved incorrectly")
    macro.report("Default argument and bare Return passed")

    with macro.execution_group('Function-based screen action', policy='wait', entry_check=lambda: macro.detect_image('ready')) as _macrion_group_1:
        if _macrion_group_1.allowed:
            tapped = tap_observation(_macrion_group_1.entry_result)
            if tapped is not True:
                raise RuntimeError("The reusable tap function did not return its result")
            macro.parallel('Owned function caller', verify_caller, name='Owned caller', function=retained, value='Gamma')
        else:
            raise RuntimeError("Ready was absent before the function-based tap")

    done = macro.wait_for(lambda: macro.detect_image('done'), timeout=5)
    if done is None:
        raise RuntimeError("The function-based tap did not reveal Done")
    if not peer_a.join(timeout=2) or not peer_b.join(timeout=2):
        raise RuntimeError("The independent function callers did not finish")
    macro.report("Reusable functions proof passed: arguments; returns; independent callers; Ready -> Done")

peer_a = macro.start_routine('First function caller', verify_caller, name='First caller', function=retained, value='Alpha')
peer_b = macro.start_routine('Second function caller', verify_caller, name='Second caller', function=retained, value='Beta')
macro.start_routine('Function-based screen roundtrip', screen_roundtrip)
