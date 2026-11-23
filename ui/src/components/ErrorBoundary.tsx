import { Component, type ReactNode } from "react";
import { Button } from "@/components/ui/button";
import { toast } from "@/stores/toast";

interface State {
  error: Error | null;
}

/** Route-level error boundary — a crashed surface gets a retry instead of a blank app. */
export class ErrorBoundary extends Component<{ children: ReactNode }, State> {
  state: State = { error: null };

  static getDerivedStateFromError(error: Error): State {
    return { error };
  }

  componentDidCatch(error: Error) {
    toast({ title: "View crashed", description: error.message, variant: "error" });
  }

  render() {
    const { error } = this.state;
    if (!error) return this.props.children;
    return (
      <div className="flex h-full flex-col items-center justify-center gap-3 p-8 text-sm">
        <p className="font-medium text-red-400">Something went wrong</p>
        <p className="max-w-md text-center text-muted-foreground">
          {error.message}
        </p>
        <Button
          variant="outline"
          size="sm"
          onClick={() => this.setState({ error: null })}
        >
          Try again
        </Button>
      </div>
    );
  }
}
